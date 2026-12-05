package br.dev.pedro.pixdemo;

import java.math.BigDecimal;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@ConditionalOnProperty(name = "pix.mercado-pago.enabled", havingValue = "true")
class MercadoPagoPix {
    private static final String PROVIDER = "MERCADO_PAGO";
    private static final String PROVIDER_ORDER_PREFIX = "mp_order_";
    private static final Pattern ORDER_ID = Pattern.compile("ORD[A-Z0-9]{1,87}");
    private final MercadoPagoClient client;
    private final PixStore store;

    MercadoPagoPix(MercadoPagoClient client, PixStore store) {
        this.client = client;
        this.store = store;
    }

    Checkout create(UUID orderId, long cents, boolean failFirstAttempt) {
        if (cents <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected positive cents");
        }
        // A local reservation survives a timeout after the remote order was created.
        store.reserveMercadoPagoOrder(orderId, cents, failFirstAttempt);
        var reserved = store.mercadoPagoOrder(orderId).orElseThrow(MercadoPagoPix::orderConflict);
        if (reserved.expectedCents() != cents || reserved.failFirstAttempt() != failFirstAttempt) {
            throw orderConflict();
        }
        String boundId = providerOrderId(reserved);
        var order = boundId == null ? client.create(orderId, cents) : client.get(boundId);
        if (!validProviderOrderId(order.id()) || !orderId.toString().equals(order.externalReference())
                || (boundId != null && !boundId.equals(order.id()))) {
            throw invalidGatewayOrder();
        }
        var payment = verifiedPix(order, cents);
        if (!store.bindMercadoPagoOrder(orderId, paymentKey(order.id()))) {
            throw orderConflict();
        }
        return new Checkout(orderId, order.id(), payment.id(), order.status(), payment.method().qrCode());
    }

    Confirmation reconcile(UUID orderId) {
        var local = store.mercadoPagoOrder(orderId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        String providerOrderId = providerOrderId(local);
        if (providerOrderId == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Retry checkout creation before reconciling");
        }
        return confirm(providerOrderId);
    }

    Confirmation confirm(String providerOrderId) {
        var order = client.get(providerOrderId);
        if (!providerOrderId.equals(order.id())) {
            throw invalidGatewayOrder();
        }
        UUID localId;
        try {
            localId = UUID.fromString(order.externalReference());
        } catch (IllegalArgumentException | NullPointerException unrelated) {
            return new Confirmation("IGNORED", null, order.status());
        }
        var match = store.mercadoPagoOrder(localId);
        if (match.isEmpty()) {
            return new Confirmation("IGNORED", null, order.status());
        }
        if (!confirmed(order.status(), order.statusDetail())) {
            return new Confirmation("AWAITING_PAYMENT", null, order.status());
        }
        long cents = match.get().expectedCents();
        var payment = verifiedPix(order, cents);
        if (!confirmed(payment.status(), payment.statusDetail())
                || !sameAmount(order.totalPaidAmount(), cents)
                || (payment.paidAmount() != null && !sameAmount(payment.paidAmount(), cents))) {
            throw invalidGatewayOrder();
        }
        // A notice can arrive while the HTTP response to checkout creation is still in flight.
        String paymentKey = paymentKey(providerOrderId);
        if (!store.bindMercadoPagoOrder(localId, paymentKey)) {
            throw orderConflict();
        }
        String eventId = "mp:confirmed:" + providerOrderId;
        boolean inserted = store.receive(PROVIDER, eventId, paymentKey, cents);
        return new Confirmation(inserted ? "ACCEPTED" : "DUPLICATE", eventId, order.status());
    }

    static boolean validProviderOrderId(String id) {
        return id != null && ORDER_ID.matcher(id.toUpperCase(Locale.ROOT)).matches();
    }

    private static MercadoPagoClient.Payment verifiedPix(MercadoPagoClient.Order order, long cents) {
        var payments = order.transactions() == null ? null : order.transactions().payments();
        if (!sameAmount(order.totalAmount(), cents) || payments == null || payments.size() != 1) {
            throw invalidGatewayOrder();
        }
        var payment = payments.getFirst();
        if (payment == null || payment.id() == null || payment.id().isBlank()
                || payment.method() == null || !"pix".equals(payment.method().id())
                || !"bank_transfer".equals(payment.method().type()) || !sameAmount(payment.amount(), cents)) {
            throw invalidGatewayOrder();
        }
        return payment;
    }

    private static boolean confirmed(String status, String detail) {
        return "processed".equals(status) && "accredited".equals(detail);
    }

    private static boolean sameAmount(BigDecimal amount, long cents) {
        return amount != null && amount.compareTo(BigDecimal.valueOf(cents, 2)) == 0;
    }

    private static String providerOrderId(PixStore.MercadoPagoOrder order) {
        return order.paymentKey().startsWith(PROVIDER_ORDER_PREFIX)
                ? order.paymentKey().substring(PROVIDER_ORDER_PREFIX.length()) : null;
    }

    private static String paymentKey(String providerOrderId) {
        return PROVIDER_ORDER_PREFIX + providerOrderId;
    }

    private static ResponseStatusException invalidGatewayOrder() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Orders API response does not match the expected Pix");
    }

    private static ResponseStatusException orderConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Order is already associated with a different checkout");
    }

    record Checkout(UUID localOrderId, String providerOrderId, String providerPaymentId,
                    String providerStatus, String qrCode) {}

    record Confirmation(String result, String eventId, String providerStatus) {}
}
