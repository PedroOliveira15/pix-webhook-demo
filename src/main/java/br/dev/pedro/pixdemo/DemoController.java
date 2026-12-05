package br.dev.pedro.pixdemo;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/demo")
class DemoController {
    private final PixStore store;

    DemoController(PixStore store) {
        this.store = store;
    }

    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    PixStore.OrderView createOrder(@RequestBody CreateOrder order) {
        if (order.expectedCents() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a positive amount in cents");
        }
        return order(store.createDemoOrder(order.expectedCents(), order.failFirstAttempt()));
    }

    @GetMapping("/orders/{orderId}")
    PixStore.OrderView order(@PathVariable UUID orderId) {
        return store.orderView(orderId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/events/{eventId}")
    PixStore.EventView event(@PathVariable String eventId) {
        return store.eventView(eventId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    record CreateOrder(long expectedCents, boolean failFirstAttempt) {}
}
