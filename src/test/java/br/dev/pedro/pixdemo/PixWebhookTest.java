package br.dev.pedro.pixdemo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pix.retry-delay=5s",
        "pix.webhook-token=" + PixWebhookTest.TOKEN
})
@Import(PixWebhookTest.TestDatabase.class)
class PixWebhookTest {
    static final String TOKEN = "pix-webhook-test-token-local-only-2026";

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void paymentStaysPendingAfterRollbackAndRetryPostsExactlyOnce() throws Exception {
        JsonNode order = newOrder(true);
        String orderId = order.get("orderId").asString();
        String paymentId = order.get("paymentId").asString();
        String eventId = newEventId();

        assertOrder(order, "PENDING", 0);
        assertThat(sendWebhook(eventId, paymentId, "49.90", TOKEN).get("result").asString()).isEqualTo("ACCEPTED");
        JsonNode retry = waitForEvent(eventId, "RETRY_SCHEDULED");
        assertThat(retry.get("attempts").asInt()).isEqualTo(1);
        assertThat(retry.get("lastError").asString()).isEqualTo("SIMULATED_FAILURE_AFTER_POSTING");
        assertOrder(get("/demo/orders/" + orderId), "PENDING", 0);

        assertThat(sendWebhook(eventId, paymentId, "49.90", TOKEN).get("result").asString()).isEqualTo("DUPLICATE");
        assertThat(waitForEvent(eventId, "PROCESSED").get("attempts").asInt()).isEqualTo(2);
        assertOrder(get("/demo/orders/" + orderId), "PAID", 1);
        assertThat(sendWebhook(eventId, paymentId, "49.90", TOKEN).get("result").asString()).isEqualTo("DUPLICATE");
        assertThat(get("/demo/events/" + eventId).get("attempts").asInt()).isEqualTo(2);
        assertOrder(get("/demo/orders/" + orderId), "PAID", 1);
    }

    @Test
    void concurrentDuplicatesAndDistinctNotificationsForTheSamePaymentPostOnce() throws Exception {
        JsonNode order = newOrder(false);
        String paymentId = order.get("paymentId").asString();
        String eventId = newEventId();
        String otherEventId = newEventId();

        var deliveries = IntStream.range(0, 10)
                .mapToObj(index -> http.sendAsync(webhookRequest(index == 0 ? otherEventId : eventId,
                        paymentId, "49.90", TOKEN), HttpResponse.BodyHandlers.ofString()))
                .toList();
        var receipts = deliveries.stream()
                .map(CompletableFuture::join)
                .map(response -> decode(response, 200).get("result").asString())
                .toList();

        assertThat(receipts).filteredOn("ACCEPTED"::equals).hasSize(2);
        assertThat(receipts).filteredOn("DUPLICATE"::equals).hasSize(8);
        assertThat(waitForEvent(eventId, "PROCESSED").get("attempts").asInt()).isEqualTo(1);
        assertThat(waitForEvent(otherEventId, "PROCESSED").get("attempts").asInt()).isEqualTo(1);
        assertOrder(get("/demo/orders/" + order.get("orderId").asString()), "PAID", 1);
    }

    @Test
    void wrongAmountRequiresReviewWithoutPosting() throws Exception {
        JsonNode order = newOrder(false);
        String eventId = newEventId();

        sendWebhook(eventId, order.get("paymentId").asString(), "40.00", TOKEN);
        assertThat(waitForEvent(eventId, "REQUIRES_REVIEW").get("lastError").asString())
                .isEqualTo("AMOUNT_MISMATCH");
        assertOrder(get("/demo/orders/" + order.get("orderId").asString()), "PENDING", 0);
    }

    @Test
    void rejectsUnauthenticatedNotificationsBeforePersistingThem() throws Exception {
        JsonNode order = newOrder(false);
        String eventId = newEventId();

        var invalid = http.send(webhookRequest(eventId, order.get("paymentId").asString(), "49.90", "wrong-token"),
                HttpResponse.BodyHandlers.ofString());
        assertThat(invalid.statusCode()).isEqualTo(401);
        var lookup = http.send(request("/demo/events/" + eventId).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(lookup.statusCode()).isEqualTo(404);
        assertOrder(get("/demo/orders/" + order.get("orderId").asString()), "PENDING", 0);
    }

    private JsonNode newOrder(boolean failFirstAttempt) throws Exception {
        String body = """
                {"expectedCents":4990,"failFirstAttempt":%s}
                """.formatted(failFirstAttempt);
        var response = http.send(request("/demo/orders").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        return decode(response, 201);
    }

    private JsonNode sendWebhook(String eventId, String paymentId, String amount, String token) throws Exception {
        var response = http.send(webhookRequest(eventId, paymentId, amount, token), HttpResponse.BodyHandlers.ofString());
        return decode(response, 200);
    }

    private HttpRequest webhookRequest(String eventId, String paymentId, String amount, String token) {
        String body = """
                {"id":"%s","event":"PAYMENT_RECEIVED","payment":{"id":"%s","billingType":"PIX","value":%s}}
                """.formatted(eventId, paymentId, amount);
        return request("/webhooks/asaas").header("asaas-access-token", token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private JsonNode waitForEvent(String eventId, String expectedStatus) throws Exception {
        Instant deadline = Instant.now().plusSeconds(20);
        JsonNode event;
        do {
            event = get("/demo/events/" + eventId);
            if (event.get("status").asString().equals(expectedStatus)) {
                return event;
            }
            Thread.sleep(50);
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("Expected event status " + expectedStatus + ", got " + event);
    }

    private JsonNode get(String path) throws Exception {
        return decode(http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString()), 200);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10));
    }

    private JsonNode decode(HttpResponse<String> response, int expectedStatus) {
        assertThat(response.statusCode()).as("HTTP body: %s", response.body()).isEqualTo(expectedStatus);
        return json.readTree(response.body());
    }

    private static String newEventId() {
        return "evt_demo_" + UUID.randomUUID();
    }

    private static void assertOrder(JsonNode order, String status, int postings) {
        assertThat(order.get("status").asString()).isEqualTo(status);
        assertThat(order.get("postings").asInt()).isEqualTo(postings);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestDatabase {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:17-alpine");
        }
    }
}
