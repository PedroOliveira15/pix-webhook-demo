CREATE TABLE purchase_order (
    order_id UUID PRIMARY KEY,
    payment_id VARCHAR(120) NOT NULL UNIQUE,
    expected_cents BIGINT NOT NULL CHECK (expected_cents > 0),
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PAID')),
    fail_first_attempt BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE webhook_event (
    event_id VARCHAR(120) PRIMARY KEY,
    payment_id VARCHAR(120) NOT NULL,
    received_cents BIGINT NOT NULL CHECK (received_cents > 0),
    status VARCHAR(24) NOT NULL DEFAULT 'RECEIVED'
        CHECK (status IN ('RECEIVED', 'RETRY_SCHEDULED', 'PROCESSED', 'REQUIRES_REVIEW', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    last_error VARCHAR(120),
    received_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX webhook_ready_idx
    ON webhook_event (available_at, event_id)
    WHERE status IN ('RECEIVED', 'RETRY_SCHEDULED');

CREATE TABLE payment_posting (
    order_id UUID PRIMARY KEY REFERENCES purchase_order (order_id),
    event_id VARCHAR(120) NOT NULL UNIQUE REFERENCES webhook_event (event_id),
    amount_cents BIGINT NOT NULL CHECK (amount_cents > 0),
    posted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
