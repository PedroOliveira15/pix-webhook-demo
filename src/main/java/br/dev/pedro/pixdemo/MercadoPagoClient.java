package br.dev.pedro.pixdemo;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Component
@ConditionalOnProperty(name = "pix.mercado-pago.enabled", havingValue = "true")
class MercadoPagoClient {
    private final RestClient http;

    MercadoPagoClient(@Value("${pix.mercado-pago.api-base-url}") URI api,
                      @Value("${pix.mercado-pago.test-access-token}") String token) {
        if (token.isBlank()) {
            throw new IllegalArgumentException("Configure MERCADO_PAGO_TEST_ACCESS_TOKEN");
        }
        if (!api.equals(URI.create("https://api.mercadopago.com"))
                && !("http".equals(api.getScheme()) && "127.0.0.1".equals(api.getHost()))) {
            throw new IllegalArgumentException("Use the Mercado Pago API or a loopback fixture");
        }
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(5));
        http = RestClient.builder().baseUrl(api.toString()).requestFactory(factory)
                .defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    Order create(UUID orderId, long cents) {
        String amount = BigDecimal.valueOf(cents, 2).toPlainString();
        // APRO tells the test environment to approve this synthetic Pix automatically.
        Map<String, Object> body = Map.of("type", "online", "processing_mode", "automatic",
                "external_reference", orderId.toString(), "total_amount", amount,
                "payer", Map.of("email", "test_payer@example.com", "first_name", "APRO"),
                "transactions", Map.of("payments", List.of(Map.of("amount", amount,
                        "payment_method", Map.of("id", "pix", "type", "bank_transfer")))));
        return exchange(() -> http.post().uri("/v1/orders")
                .header("X-Idempotency-Key", orderId.toString())
                .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(Order.class));
    }

    Order get(String providerOrderId) {
        return exchange(() -> http.get().uri("/v1/orders/{id}", providerOrderId).retrieve().body(Order.class));
    }

    private Order exchange(Supplier<Order> operation) {
        try {
            Order order = operation.get();
            if (order == null) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Empty Orders API response");
            }
            return order;
        } catch (RestClientResponseException error) {
            int providerStatus = error.getStatusCode().value();
            boolean retryable = providerStatus >= 500 || providerStatus == 429 || providerStatus == 409;
            throw new ResponseStatusException(
                    retryable ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.BAD_GATEWAY,
                    "Orders API returned HTTP " + providerStatus);
        } catch (RestClientException error) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Orders API unavailable");
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Order(String id, @JsonProperty("external_reference") String externalReference,
                 String status, @JsonProperty("status_detail") String statusDetail,
                 @JsonProperty("total_amount") BigDecimal totalAmount,
                 @JsonProperty("total_paid_amount") BigDecimal totalPaidAmount, Transactions transactions) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Transactions(List<Payment> payments) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Payment(String id, String status, @JsonProperty("status_detail") String statusDetail,
                   BigDecimal amount, @JsonProperty("paid_amount") BigDecimal paidAmount,
                   @JsonProperty("payment_method") PaymentMethod method) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PaymentMethod(String id, String type, @JsonProperty("qr_code") String qrCode) {}
}
