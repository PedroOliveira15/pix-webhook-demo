package br.dev.pedro.pixdemo;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PixStore {
    private final JdbcClient jdbc;

    PixStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    boolean receive(String eventId, String paymentId, long receivedCents) {
        return receive("ASAAS", eventId, paymentId, receivedCents);
    }

    boolean receive(String provider, String eventId, String paymentId, long receivedCents) {
        return jdbc.sql("""
                INSERT INTO webhook_event (event_id, payment_id, received_cents, provider)
                VALUES (:eventId, :paymentId, :cents, :provider)
                ON CONFLICT (event_id) DO NOTHING
                """)
                .param("provider", provider)
                .param("eventId", eventId)
                .param("paymentId", paymentId)
                .param("cents", receivedCents)
                .update() == 1;
    }

    Optional<Event> lockNextEvent() {
        return jdbc.sql("""
                SELECT event_id, payment_id, received_cents, attempts, provider
                FROM webhook_event
                WHERE status IN ('RECEIVED', 'RETRY_SCHEDULED') AND available_at <= CURRENT_TIMESTAMP
                ORDER BY available_at, event_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """)
                .query((row, index) -> new Event(row.getString("event_id"), row.getString("payment_id"),
                        row.getLong("received_cents"), row.getInt("attempts"), row.getString("provider")))
                .optional();
    }

    Optional<Order> lockOrderForPayment(Event event) {
        return jdbc.sql("""
                SELECT order_id, expected_cents, status, fail_first_attempt
                FROM purchase_order WHERE payment_id = :paymentId AND provider = :provider FOR UPDATE
                """)
                .param("paymentId", event.paymentId())
                .param("provider", event.provider())
                .query((row, index) -> new Order(row.getObject("order_id", UUID.class),
                        row.getLong("expected_cents"), row.getString("status"), row.getBoolean("fail_first_attempt")))
                .optional();
    }

    void postPayment(Order order, Event event) {
        jdbc.sql("""
                INSERT INTO payment_posting (order_id, event_id, amount_cents)
                VALUES (:orderId, :eventId, :cents)
                """)
                .param("orderId", order.id())
                .param("eventId", event.id())
                .param("cents", event.receivedCents())
                .update();
        jdbc.sql("UPDATE purchase_order SET status = 'PAID' WHERE order_id = :orderId")
                .param("orderId", order.id())
                .update();
    }

    void complete(Event event, String status, String error) {
        jdbc.sql("""
                UPDATE webhook_event
                SET status = :status, attempts = attempts + 1, last_error = COALESCE(:error, last_error)
                WHERE event_id = :eventId
                """)
                .param("status", status)
                .param("eventId", event.id())
                .param("error", error, Types.VARCHAR)
                .update();
    }

    void scheduleRetry(Event event, Instant availableAt, String error) {
        jdbc.sql("""
                UPDATE webhook_event SET status = 'RETRY_SCHEDULED', attempts = attempts + 1,
                    available_at = :availableAt, last_error = :error
                WHERE event_id = :eventId
                """)
                .param("availableAt", Timestamp.from(availableAt))
                .param("eventId", event.id())
                .param("error", error)
                .update();
    }

    UUID createDemoOrder(long cents, boolean failFirstAttempt) {
        UUID orderId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO purchase_order (order_id, payment_id, expected_cents, fail_first_attempt)
                VALUES (:orderId, :paymentId, :cents, :failFirstAttempt)
                """)
                .param("orderId", orderId)
                .param("paymentId", "pay_demo_" + orderId)
                .param("cents", cents)
                .param("failFirstAttempt", failFirstAttempt)
                .update();
        return orderId;
    }

    void reserveMercadoPagoOrder(UUID orderId, long cents, boolean failFirstAttempt) {
        jdbc.sql("""
                INSERT INTO purchase_order (order_id, payment_id, expected_cents, fail_first_attempt, provider)
                VALUES (:orderId, :pendingKey, :cents, :failFirstAttempt, 'MERCADO_PAGO')
                ON CONFLICT (order_id) DO NOTHING
                """)
                .param("orderId", orderId)
                .param("pendingKey", "mp_pending_" + orderId)
                .param("cents", cents)
                .param("failFirstAttempt", failFirstAttempt)
                .update();
    }

    Optional<MercadoPagoOrder> mercadoPagoOrder(UUID orderId) {
        return jdbc.sql("""
                SELECT payment_id, expected_cents, fail_first_attempt
                FROM purchase_order WHERE order_id = :orderId AND provider = 'MERCADO_PAGO'
                """)
                .param("orderId", orderId)
                .query((row, index) -> new MercadoPagoOrder(row.getString("payment_id"),
                        row.getLong("expected_cents"), row.getBoolean("fail_first_attempt")))
                .optional();
    }

    boolean bindMercadoPagoOrder(UUID orderId, String paymentKey) {
        return jdbc.sql("""
                UPDATE purchase_order SET payment_id = :paymentKey
                WHERE order_id = :orderId AND provider = 'MERCADO_PAGO'
                    AND payment_id IN (:pendingKey, :paymentKey)
                """)
                .param("orderId", orderId)
                .param("pendingKey", "mp_pending_" + orderId)
                .param("paymentKey", paymentKey)
                .update() == 1;
    }

    Optional<OrderView> orderView(UUID orderId) {
        return jdbc.sql("""
                SELECT o.order_id, o.payment_id, o.expected_cents, o.status,
                    (SELECT COUNT(*) FROM payment_posting p WHERE p.order_id = o.order_id) AS postings
                FROM purchase_order o WHERE o.order_id = :orderId
                """)
                .param("orderId", orderId)
                .query((row, index) -> new OrderView(row.getObject("order_id", UUID.class),
                        row.getString("payment_id"), row.getLong("expected_cents"), row.getString("status"),
                        row.getLong("postings")))
                .optional();
    }

    Optional<EventView> eventView(String eventId) {
        return jdbc.sql("""
                SELECT event_id, payment_id, status, attempts, last_error
                FROM webhook_event WHERE event_id = :eventId
                """)
                .param("eventId", eventId)
                .query((row, index) -> new EventView(row.getString("event_id"), row.getString("payment_id"),
                        row.getString("status"), row.getInt("attempts"), row.getString("last_error")))
                .optional();
    }

    record Event(String id, String paymentId, long receivedCents, int attempts, String provider) {}

    record MercadoPagoOrder(String paymentKey, long expectedCents, boolean failFirstAttempt) {}

    record Order(UUID id, long expectedCents, String status, boolean failFirstAttempt) {}

    record OrderView(UUID orderId, String paymentId, long expectedCents, String status, long postings) {}

    record EventView(String eventId, String paymentId, String status, int attempts, String lastError) {}
}
