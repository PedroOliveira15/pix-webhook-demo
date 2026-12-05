package br.dev.pedro.pixdemo;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class AsaasWebhookController {
    private final PixStore store;
    private final byte[] webhookToken;

    AsaasWebhookController(PixStore store, @Value("${pix.webhook-token}") String webhookToken) {
        this.store = store;
        if (webhookToken.isBlank()) {
            throw new IllegalArgumentException("Pix webhook token must not be blank");
        }
        this.webhookToken = webhookToken.getBytes(StandardCharsets.UTF_8);
    }

    @PostMapping("/webhooks/asaas")
    WebhookReceipt receive(@RequestHeader(name = "asaas-access-token", required = false) String token,
                           @RequestBody Notification notification) {
        if (token == null || !MessageDigest.isEqual(webhookToken, token.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        Payment payment = notification.payment();
        if (!"PAYMENT_RECEIVED".equals(notification.event())) {
            return new WebhookReceipt("IGNORED");
        }
        if (payment == null || invalidId(notification.id()) || notification.id().startsWith("mp:")
                || invalidId(payment.id()) || payment.value() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Incomplete payment notification");
        }
        if (!"PIX".equals(payment.billingType())) {
            return new WebhookReceipt("IGNORED");
        }

        long cents;
        try {
            cents = payment.value().movePointRight(2).longValueExact();
        } catch (ArithmeticException invalidAmount) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected an amount in BRL with whole cents");
        }
        if (cents <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a positive amount");
        }

        // The insert runs in autocommit. Acknowledgment follows durable storage.
        boolean inserted = store.receive(notification.id(), payment.id(), cents);
        return new WebhookReceipt(inserted ? "ACCEPTED" : "DUPLICATE");
    }

    private static boolean invalidId(String id) {
        return id == null || id.isBlank() || id.length() > 120;
    }

    record Notification(String id, String event, Payment payment) {}

    record Payment(String id, BigDecimal value, String billingType) {}

    record WebhookReceipt(String result) {}
}
