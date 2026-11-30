-- Initiative 2, Phase 4: dual writes to ScyllaDB.

-- Migration switches as data (like feature_flags): changing the row switches every instance within about 5 s, no deploy.
CREATE TABLE migration_settings (
    setting_key   text        PRIMARY KEY,
    setting_value text        NOT NULL,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CHECK (setting_key <> 'entitlement-write-strategy'
           OR setting_value IN ('OLD_ONLY', 'DUAL_OLD_PRIMARY', 'DUAL_NEW_PRIMARY', 'NEW_ONLY'))
);
INSERT INTO migration_settings (setting_key, setting_value) VALUES ('entitlement-write-strategy', 'OLD_ONLY');

-- Transactional outbox: in DUAL_OLD_PRIMARY each entitlement write to PostgreSQL inserts its ScyllaDB write here IN THE
-- SAME TRANSACTION, so "written to the old store" and "owed to the new store" commit together. A row is deleted once
-- ScyllaDB has acknowledged it; a relay retries whatever is left (ScyllaDB down, process killed after the commit).
CREATE TABLE entitlement_outbox (
    outbox_id            bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id              text        NOT NULL,
    first_order_eligible boolean     NOT NULL,
    repeat_tier          text        NOT NULL CHECK (repeat_tier IN ('NONE','BRONZE','SILVER','GOLD')),
    version              bigint      NOT NULL CHECK (version >= 1),
    updated_at           timestamptz NOT NULL,
    created_at           timestamptz NOT NULL DEFAULT now(),
    next_attempt_at      timestamptz NOT NULL DEFAULT now(),
    attempts             integer     NOT NULL DEFAULT 0,
    last_error           text
);
-- The relay asks "what is due now?"; the oldest row's age is the backlog metric.
CREATE INDEX entitlement_outbox_due_idx ON entitlement_outbox (next_attempt_at);
