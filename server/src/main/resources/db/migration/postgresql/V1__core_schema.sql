-- Core schema of the PostgreSQL storage backend (PRD-technical.md, Storage; bead taskplan-rxz.13).
-- Flyway runs this once; the statements are plain DDL so a re-run of the migration is never needed.

-- One row per resource: the only table holding current state. Ids are unique across plans (PRD decision),
-- so the primary key is (type, id); the plan is a column with a btree index.
CREATE TABLE resource (
    type             text        NOT NULL,
    id               text        NOT NULL,
    plan             text        NOT NULL,
    version          bigint      NOT NULL,
    created_time     timestamptz NOT NULL,
    updated_time     timestamptz NOT NULL,
    created_by       text        NOT NULL,
    updated_by       text        NOT NULL,
    labels           jsonb       NOT NULL DEFAULT '{}'::jsonb,
    body             jsonb       NOT NULL DEFAULT '{}'::jsonb,
    owner_references jsonb       NOT NULL DEFAULT '[]'::jsonb,
    finalizers       jsonb       NOT NULL DEFAULT '[]'::jsonb,
    expire_time      timestamptz,
    deletion_time    timestamptz,
    PRIMARY KEY (type, id)
);

CREATE INDEX resource_plan_idx ON resource (plan);
CREATE INDEX resource_expire_idx ON resource (expire_time) WHERE expire_time IS NOT NULL;

-- Single-row revision counter. Every write transaction locks this row first (SELECT ... FOR UPDATE), so commits are
-- serialized and revisions are gap-free in commit order (PRD-technical.md, Revision ordering caveat, option 1).
CREATE TABLE revision (
    id    smallint PRIMARY KEY CHECK (id = 1),
    value bigint   NOT NULL
);

INSERT INTO revision (id, value) VALUES (1, 0);

-- Day-based id counters: next day id is UPDATE ... SET next = next + 1 RETURNING next (upsert on first use).
CREATE TABLE id_counter (
    day  text   PRIMARY KEY,
    next bigint NOT NULL
);
