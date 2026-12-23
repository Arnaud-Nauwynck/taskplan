-- Event outbox and audit log of the PostgreSQL storage backend (bead taskplan-rxz.14).

-- One row per committed write, inserted in the transaction that writes the resource. Watch tailers read it in revision
-- order; compaction deletes a prefix of it.
CREATE TABLE event (
    revision        bigint      PRIMARY KEY,
    type            text        NOT NULL,
    plan            text        NOT NULL,
    id              text        NOT NULL,
    event_type      text        NOT NULL,
    object          jsonb       NOT NULL,
    previous_labels jsonb,
    time            timestamptz NOT NULL
);

CREATE INDEX event_time_idx ON event (time);

-- The audit log: one row per committed write, never compacted. Partitioned by month; the store creates a partition
-- (audit_yYYYYmMM) in the first write transaction of its month.
CREATE TABLE audit (
    revision   bigint      NOT NULL,
    time       timestamptz NOT NULL,
    actor      text        NOT NULL,
    verb       text        NOT NULL,
    type       text        NOT NULL,
    plan       text        NOT NULL,
    id         text        NOT NULL,
    patch      jsonb       NOT NULL,
    request_id text,
    PRIMARY KEY (revision, time)
) PARTITION BY RANGE (time);

CREATE INDEX audit_resource_idx ON audit (type, id, revision);

-- Watches can resume from this revision or later. Writes made before this migration have no events.
ALTER TABLE revision ADD COLUMN compacted bigint NOT NULL DEFAULT 0;
UPDATE revision SET compacted = value;
