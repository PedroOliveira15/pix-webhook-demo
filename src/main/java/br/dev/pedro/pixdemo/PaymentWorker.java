package br.dev.pedro.pixdemo;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class PaymentWorker {
    private final PixStore store;
    private final TransactionTemplate transaction;
    private final Duration retryDelay;
    private final int maxAttempts;

    PaymentWorker(PixStore store, TransactionTemplate transaction,
                  @Value("${pix.retry-delay}") Duration retryDelay,
                  @Value("${pix.max-attempts}") int maxAttempts) {
        this.store = store;
        this.transaction = transaction;
        this.retryDelay = retryDelay;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${pix.poll-interval-ms}")
    void processNext() {
        transaction.executeWithoutResult(status -> {
            var nextEvent = store.lockNextEvent();
            if (nextEvent.isEmpty()) {
                return;
            }

            PixStore.Event event = nextEvent.get();
            // Keep the event locked while rolling back only the failed payment attempt.
            Object attempt = status.createSavepoint();
            try {
                process(event);
            } catch (SimulatedFailure | TransientDataAccessException failure) {
                status.rollbackToSavepoint(attempt);
                String error = failure instanceof SimulatedFailure
                        ? "SIMULATED_FAILURE_AFTER_POSTING" : "TRANSIENT_DATABASE_FAILURE";
                if (event.attempts() + 1 < maxAttempts) {
                    store.scheduleRetry(event, Instant.now().plus(retryDelay), error);
                } else {
                    store.complete(event, "FAILED", error);
                }
            }
            status.releaseSavepoint(attempt);
        });
    }

    private void process(PixStore.Event event) {
        var matchingOrder = store.lockOrderForPayment(event.paymentId());
        if (matchingOrder.isEmpty()) {
            store.complete(event, "REQUIRES_REVIEW", "PAYMENT_WITHOUT_ORDER");
            return;
        }

        PixStore.Order order = matchingOrder.get();
        if (order.expectedCents() != event.receivedCents()) {
            store.complete(event, "REQUIRES_REVIEW", "AMOUNT_MISMATCH");
            return;
        }
        if (order.status().equals("PENDING")) {
            store.postPayment(order, event);
            if (order.failFirstAttempt() && event.attempts() == 0) {
                throw new SimulatedFailure();
            }
        }
        store.complete(event, "PROCESSED", null);
    }

    private static final class SimulatedFailure extends RuntimeException {}
}
