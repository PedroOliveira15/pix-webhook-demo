package br.dev.pedro.pixdemo;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@ConditionalOnProperty(name = "pix.mercado-pago.enabled", havingValue = "true")
class MercadoPagoController {
    private static final Pattern TIMESTAMP = Pattern.compile("(?:^|,)\\s*ts=(\\d{1,18})(?=,|$)");
    private static final Pattern SIGNATURE = Pattern.compile("(?:^|,)\\s*v1=([a-fA-F0-9]{64})(?=,|$)");
    private final MercadoPagoPix pix;
    private final byte[] secret;

    MercadoPagoController(MercadoPagoPix pix, @Value("${pix.mercado-pago.webhook-secret}") String secret) {
        this.pix = pix;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    @PutMapping("/demo/mercado-pago/orders/{orderId}")
    MercadoPagoPix.Checkout checkout(@PathVariable UUID orderId, @RequestBody CheckoutRequest request) {
        return pix.create(orderId, request.expectedCents(), request.failFirstAttempt());
    }

    @PostMapping("/demo/mercado-pago/orders/{orderId}/reconcile")
    MercadoPagoPix.Confirmation reconcile(@PathVariable UUID orderId) {
        return pix.reconcile(orderId);
    }

    @PostMapping("/webhooks/mercado-pago")
    MercadoPagoPix.Confirmation webhook(@RequestHeader(name = "x-signature", defaultValue = "") String signature,
                                       @RequestHeader(name = "x-request-id", defaultValue = "") String requestId,
                                       @RequestParam(name = "data.id", defaultValue = "") String dataId,
                                       @RequestBody Notice notice) {
        if (secret.length == 0) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Configure the test webhook secret");
        }
        if (!MercadoPagoPix.validProviderOrderId(dataId) || !signed(signature, requestId, dataId)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }
        if (notice.liveMode() || !"order".equals(notice.type())
                || notice.data() == null || !dataId.equalsIgnoreCase(notice.data().id())) {
            return new MercadoPagoPix.Confirmation("IGNORED", null, null);
        }
        // The signed ID selects the order; amounts and status come from the authenticated Orders API.
        return pix.confirm(dataId.toUpperCase(Locale.ROOT));
    }

    private boolean signed(String header, String requestId, String dataId) {
        var timestamp = TIMESTAMP.matcher(header);
        var sentSignature = SIGNATURE.matcher(header);
        if (requestId.isBlank() || !timestamp.find() || !sentSignature.find()) {
            return false;
        }
        String manifest = "id:" + dataId.toLowerCase(Locale.ROOT)
                + ";request-id:" + requestId + ";ts:" + timestamp.group(1) + ";";
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] calculated = mac.doFinal(manifest.getBytes(StandardCharsets.UTF_8));
            return MessageDigest.isEqual(calculated, HexFormat.of().parseHex(sentSignature.group(1)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", error);
        }
    }

    record CheckoutRequest(long expectedCents, boolean failFirstAttempt) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Notice(String type, @JsonProperty("live_mode") boolean liveMode, NoticeData data) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record NoticeData(String id) {}
}
