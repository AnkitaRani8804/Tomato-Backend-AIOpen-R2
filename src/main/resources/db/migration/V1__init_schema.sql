-- Tomato Live initial schema matching the evaluation contract
-- All timestamps, offer expirations, and scheduling MUST use PostgreSQL NOW().
-- High-frequency (5s) rider GPS pings are NEVER written to PostgreSQL (stored in Redis only).

CREATE TABLE users (
    id              UUID PRIMARY KEY,
    email           VARCHAR(255) NOT NULL UNIQUE,
    full_name       VARCHAR(255) NOT NULL,
    role            VARCHAR(32)  NOT NULL CHECK (role IN ('CUSTOMER', 'RIDER', 'RESTAURANT', 'ADMIN')),
    password_hash   VARCHAR(255) NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE riders (
    id              UUID PRIMARY KEY,
    user_id         UUID         UNIQUE REFERENCES users (id),
    display_name    VARCHAR(255) NOT NULL,
    status          VARCHAR(32)  NOT NULL CHECK (status IN ('OFFLINE', 'ONLINE')) DEFAULT 'ONLINE',
    capacity        INT          NOT NULL DEFAULT 2 CHECK (capacity >= 1),
    active_load     INT          NOT NULL DEFAULT 0 CHECK (active_load >= 0 AND active_load <= capacity),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_riders_status_load ON riders (status, active_load, capacity);

CREATE TABLE orders (
    id              UUID PRIMARY KEY,
    customer_id     UUID             NOT NULL,
    restaurant_id   UUID             NOT NULL,
    rider_id        UUID             REFERENCES riders (id),
    idempotency_key VARCHAR(128)     NOT NULL UNIQUE,
    request_hash    CHAR(64)         NOT NULL,
    status          VARCHAR(32)      NOT NULL CHECK (status IN (
                        'PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'
                    )),
    payment_status  VARCHAR(32)      NOT NULL CHECK (payment_status IN ('PENDING', 'PAID')) DEFAULT 'PENDING',
    delay_reason    VARCHAR(32)      NOT NULL CHECK (delay_reason IN (
                        'ON_TRACK', 'PAYMENT_PENDING', 'RESTAURANT_SLOW', 'NO_RIDER_AVAILABLE', 'RIDER_SLOW'
                    )) DEFAULT 'PAYMENT_PENDING',
    total           NUMERIC(12, 2)   NOT NULL CHECK (total >= 0),
    currency        CHAR(3)          NOT NULL DEFAULT 'INR',
    pickup_lat      DOUBLE PRECISION NOT NULL,
    pickup_lng      DOUBLE PRECISION NOT NULL,
    dropoff_lat     DOUBLE PRECISION NOT NULL,
    dropoff_lng     DOUBLE PRECISION NOT NULL,
    items_json      JSONB            NOT NULL DEFAULT '[]'::jsonb,
    version         BIGINT           NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_orders_customer ON orders (customer_id, created_at DESC);
CREATE INDEX idx_orders_status ON orders (status);
CREATE INDEX idx_orders_payment_status ON orders (payment_status);
CREATE INDEX idx_orders_rider ON orders (rider_id) WHERE rider_id IS NOT NULL;

CREATE TABLE order_status_history (
    id              BIGSERIAL PRIMARY KEY,
    order_id        UUID         NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    from_status     VARCHAR(32),
    to_status       VARCHAR(32)  NOT NULL,
    changed_by      UUID,
    note            TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_order_status_history_order ON order_status_history (order_id, created_at ASC);

CREATE TABLE processed_webhooks (
    event_id        VARCHAR(128) PRIMARY KEY,
    event_type      VARCHAR(64)  NOT NULL DEFAULT 'payment',
    order_id        UUID         REFERENCES orders (id) ON DELETE SET NULL,
    payload_json    JSONB        NOT NULL DEFAULT '{}'::jsonb,
    processed_at    TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE dispatch_jobs (
    id              UUID PRIMARY KEY,
    order_id        UUID        NOT NULL UNIQUE REFERENCES orders (id) ON DELETE CASCADE,
    job_type        VARCHAR(32) NOT NULL DEFAULT 'DISPATCH' CHECK (job_type IN ('DISPATCH')),
    status          VARCHAR(32) NOT NULL CHECK (status IN ('PENDING', 'ASSIGNED', 'CANCELLED')) DEFAULT 'PENDING',
    attempts        INT         NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_dispatch_jobs_due ON dispatch_jobs (status, next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE dispatch_offers (
    id              UUID PRIMARY KEY,
    order_id        UUID             NOT NULL REFERENCES orders (id) ON DELETE CASCADE,
    rider_id        UUID             NOT NULL REFERENCES riders (id) ON DELETE CASCADE,
    status          VARCHAR(32)      NOT NULL CHECK (status IN (
                        'OFFERED', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'SUPERSEDED'
                    )) DEFAULT 'OFFERED',
    distance_km     DOUBLE PRECISION,
    expires_at      TIMESTAMPTZ      NOT NULL,
    created_at      TIMESTAMPTZ      NOT NULL DEFAULT NOW(),
    accepted_at     TIMESTAMPTZ,
    responded_at    TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_dispatch_offer_offered_pair
    ON dispatch_offers (order_id, rider_id)
    WHERE status = 'OFFERED';

CREATE INDEX idx_dispatch_offers_rider_offered
    ON dispatch_offers (rider_id, expires_at)
    WHERE status = 'OFFERED';

CREATE INDEX idx_dispatch_offers_order_status
    ON dispatch_offers (order_id, status);

CREATE INDEX idx_dispatch_offers_expiring
    ON dispatch_offers (expires_at)
    WHERE status = 'OFFERED';
