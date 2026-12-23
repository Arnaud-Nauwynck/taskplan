-- State every server instance must agree on (bead taskplan-h3h).

-- Idempotency-Key records. A row without a resource is a create still running on the request named by owner.
CREATE TABLE idempotency_record (
    principal   text        NOT NULL,
    key         text        NOT NULL,
    owner       text        NOT NULL,
    recorded_at timestamptz NOT NULL,
    fingerprint text,
    -- the created resource as JSON; text, not jsonb, so a replay keeps the member order
    resource    text,
    PRIMARY KEY (principal, key)
);

CREATE INDEX idempotency_record_time_idx ON idempotency_record (recorded_at);

-- Server secrets the instances share when none is configured: API key pepper, token signing keys, bootstrap token hash.
CREATE TABLE server_secret (
    name  text PRIMARY KEY,
    value text NOT NULL
);
