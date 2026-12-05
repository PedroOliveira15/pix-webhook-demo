package br.dev.pedro.pixdemo;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "pix.retry-delay=5s")
@Import(PixWebhookTest.TestDatabase.class)
class MercadoPagoPixTest {
    private static final String SECRET = "local-test-webhook-secret";
    private static final String TOKEN = "local-test-orders-token";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final OrdersFixture GATEWAY = new OrdersFixture();
    private static final String CHECKOUT = "/demo/mercado-pago/orders/";
    private static final String CHECKOUT_BODY = """
            {"expectedCents":5000,"failFirstAttempt":true}
            """;
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    @DynamicPropertySource
    static void useLocalOrdersApi(DynamicPropertyRegistry properties) {
        properties.add("pix.mercado-pago.enabled", () -> true);
        properties.add("pix.mercado-pago.api-base-url", GATEWAY::baseUrl);
        properties.add("pix.mercado-pago.test-access-token", () -> TOKEN);
        properties.add("pix.mercado-pago.webhook-secret", () -> SECRET);
    }

    @AfterAll
    static void stopFixture() {
        GATEWAY.close();
    }

    @Test
    void retryAfterLostCreationResponseUsesOneRemoteOrder() throws Exception {
        UUID localId = UUID.randomUUID();
        GATEWAY.loseNextCreateResponse.add(localId);
        call("PUT", CHECKOUT + localId, CHECKOUT_BODY, 503);
        var created = call("PUT", CHECKOUT + localId, CHECKOUT_BODY, 200);
        var repeated = call("PUT", CHECKOUT + localId, CHECKOUT_BODY, 200);
        assertThat(repeated.get("providerOrderId").asString()).isEqualTo(created.get("providerOrderId").asString());
        assertThat(GATEWAY.createCalls.get(localId).get()).isEqualTo(2);
        assertThat(created.get("providerStatus").asString()).isEqualTo("action_required");
        assertThat(created.get("qrCode").asString()).isEqualTo("fixture-qr-code");
        call("PUT", CHECKOUT + localId, """
                {"expectedCents":5100,"failFirstAttempt":true}
                """, 409);
        System.out.println("Mercado Pago fixture: 2 POSTs com a mesma chave; 1 order remota; repetição retorna o mesmo ID.");
    }

    @Test
    void signedWebhooksRetryAndPostOnlyOnce() throws Exception {
        UUID localId = UUID.randomUUID();
        String remoteId = call("PUT", CHECKOUT + localId, CHECKOUT_BODY, 200).get("providerOrderId").asString();
        assertThat(call("POST", CHECKOUT + localId + "/reconcile", "", 200).get("result").asString())
                .isEqualTo("AWAITING_PAYMENT");
        GATEWAY.approvedAmounts.put(remoteId, "50.00");
        String eventId = "mp:confirmed:" + remoteId;

        var deliveries = IntStream.range(0, 10).mapToObj(index ->
                http.sendAsync(webhook(remoteId, SECRET), HttpResponse.BodyHandlers.ofString())).toList();
        var results = deliveries.stream().map(CompletableFuture::join)
                .map(response -> decode(response, 200).get("result").asString()).toList();
        assertThat(results).filteredOn("ACCEPTED"::equals).hasSize(1);
        assertThat(results).filteredOn("DUPLICATE"::equals).hasSize(9);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            var event = call("GET", "/demo/events/" + eventId, "", 200);
            assertThat(event.get("status").asString()).isEqualTo("RETRY_SCHEDULED");
            assertThat(event.get("attempts").asInt()).isEqualTo(1);
            assertThat(event.get("lastError").asString()).isEqualTo("SIMULATED_FAILURE_AFTER_POSTING");
        });
        assertOrder(localId, "PENDING", 0);
        await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
            var event = call("GET", "/demo/events/" + eventId, "", 200);
            assertThat(event.get("status").asString()).isEqualTo("PROCESSED");
            assertThat(event.get("attempts").asInt()).isEqualTo(2);
        });
        assertOrder(localId, "PAID", 1);
        var replay = decode(http.send(webhook(remoteId, SECRET), HttpResponse.BodyHandlers.ofString()), 200);
        assertThat(replay.get("result").asString()).isEqualTo("DUPLICATE");
        assertThat(call("POST", CHECKOUT + localId + "/reconcile", "", 200).get("result").asString())
                .isEqualTo("DUPLICATE");
        assertOrder(localId, "PAID", 1);
        String ledger = jdbc.sql("""
                SELECT o.status || '|' || count(p.order_id) || '|' || sum(p.amount_cents)
                FROM purchase_order o LEFT JOIN payment_posting p USING (order_id)
                WHERE o.order_id = :id GROUP BY o.status
                """).param("id", localId).query(String.class).single();
        assertThat(ledger).isEqualTo("PAID|1|5000");
        System.out.println("Mercado Pago fixture: 10 webhooks concorrentes, 1 aceito e 9 duplicados; "
                + "PENDING|0 após rollback; 2 tentativas; após reenvio e conciliação: " + ledger + " no PostgreSQL.");
    }

    @Test
    void invalidSignatureAndWrongPaidAmountDoNotPost() throws Exception {
        UUID localId = UUID.randomUUID();
        String remoteId = call("PUT", CHECKOUT + localId, CHECKOUT_BODY, 200).get("providerOrderId").asString();
        GATEWAY.approvedAmounts.put(remoteId, "49.99");
        decode(http.send(webhook(remoteId, "wrong-secret"), HttpResponse.BodyHandlers.ofString()), 401);
        decode(http.send(webhook(remoteId, SECRET), HttpResponse.BodyHandlers.ofString()), 502);
        call("GET", "/demo/events/mp:confirmed:" + remoteId, "", 404);
        assertOrder(localId, "PENDING", 0);
        System.out.println("Mercado Pago fixture: assinatura inválida 401; valor divergente 502; nenhuma baixa.");
    }

    private void assertOrder(UUID id, String status, int postings) throws Exception {
        var order = call("GET", "/demo/orders/" + id, "", 200);
        assertThat(order.get("status").asString()).isEqualTo(status);
        assertThat(order.get("postings").asInt()).isEqualTo(postings);
    }

    private JsonNode call(String method, String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(uri(path)).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return decode(http.send(request, HttpResponse.BodyHandlers.ofString()), expected);
    }

    private HttpRequest webhook(String remoteId, String key) {
        String requestId = UUID.randomUUID().toString();
        String time = Long.toString(Instant.now().toEpochMilli());
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String manifest = "id:%s;request-id:%s;ts:%s;".formatted(remoteId.toLowerCase(Locale.ROOT), requestId, time);
            String signature = HexFormat.of().formatHex(mac.doFinal(manifest.getBytes(StandardCharsets.UTF_8)));
            return HttpRequest.newBuilder(uri("/webhooks/mercado-pago?data.id=" + remoteId))
                    .header("x-signature", "ts=" + time + ",v1=" + signature)
                    .header("x-request-id", requestId)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("""
                            {"type":"order","action":"order.processed","live_mode":false,"data":{"id":"%s"}}
                            """.formatted(remoteId))).build();
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static JsonNode decode(HttpResponse<String> response, int expected) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return JSON.readTree(response.body());
    }

    private static final class OrdersFixture implements AutoCloseable {
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
        private final Map<String, FixtureOrder> orders = new ConcurrentHashMap<>();
        private final Map<String, String> approvedAmounts = new ConcurrentHashMap<>();
        private final Map<UUID, AtomicInteger> createCalls = new ConcurrentHashMap<>();
        private final Set<UUID> loseNextCreateResponse = ConcurrentHashMap.newKeySet();

        OrdersFixture() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            server.setExecutor(requests);
            server.createContext("/v1/orders", this::handle);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    respond(exchange, 401, "{}");
                } else if ("POST".equals(exchange.getRequestMethod())) {
                    create(exchange);
                } else {
                    String id = exchange.getRequestURI().getPath().substring("/v1/orders/".length());
                    var order = orders.get(id);
                    respond(exchange, order == null ? 404 : 200, order == null ? "{}" : orderBody(order));
                }
            }
        }

        private void create(HttpExchange exchange) throws IOException {
            var input = JSON.readTree(exchange.getRequestBody());
            UUID id = UUID.fromString(input.get("external_reference").asString());
            String amount = input.get("total_amount").asString();
            var payment = input.path("transactions").path("payments").get(0);
            if (!id.toString().equals(exchange.getRequestHeaders().getFirst("X-Idempotency-Key"))
                    || !"APRO".equals(input.path("payer").path("first_name").asString())
                    || !"online".equals(input.path("type").asString())
                    || !"automatic".equals(input.path("processing_mode").asString())
                    || !amount.equals(payment.path("amount").asString())
                    || !"pix".equals(payment.path("payment_method").path("id").asString())
                    || !"bank_transfer".equals(payment.path("payment_method").path("type").asString())) {
                respond(exchange, 400, "{}");
                return;
            }
            createCalls.computeIfAbsent(id, key -> new AtomicInteger()).incrementAndGet();
            String remoteId = "ORDTEST" + id.toString().replace("-", "").toUpperCase(Locale.ROOT);
            var order = orders.computeIfAbsent(remoteId, key -> new FixtureOrder(remoteId, id, amount));
            if (loseNextCreateResponse.remove(id)) {
                respond(exchange, 503, "{}");
                return;
            }
            respond(exchange, 201, orderBody(order));
        }

        private String orderBody(FixtureOrder order) {
            String paid = approvedAmounts.get(order.id());
            String status = paid == null ? "action_required" : "processed";
            String detail = paid == null ? "waiting_transfer" : "accredited";
            return """
                    {
                      "id":"%s", "external_reference":"%s", "status":"%s", "status_detail":"%s",
                      "total_amount":"%s", "total_paid_amount":"%s", "transactions":{"payments":[{
                        "id":"PAYTEST", "status":"%s", "status_detail":"%s", "amount":"%s", "paid_amount":"%s",
                        "payment_method":{"id":"pix","type":"bank_transfer","qr_code":"fixture-qr-code"}
                      }]}
                    }
                    """.formatted(order.id(), order.localId(), status, detail, order.amount(), paid == null ? "0.00" : paid,
                    status, detail, order.amount(), paid == null ? "0.00" : paid);
        }

        private static void respond(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        @Override
        public void close() {
            server.stop(0);
            requests.close();
        }

        record FixtureOrder(String id, UUID localId, String amount) {}
    }
}
