-- Source of truth for the discount service (Initiative 1, Phase 1 design; Phase 3 creation).
-- Money is NUMERIC, never float. Constraints are a second line of defence behind application logic.

CREATE TABLE entitlements (
    user_id              text        PRIMARY KEY,
    first_order_eligible boolean     NOT NULL,
    repeat_tier          text        NOT NULL CHECK (repeat_tier IN ('NONE','BRONZE','SILVER','GOLD')),
    version              bigint      NOT NULL CHECK (version >= 0),
    updated_at           timestamptz NOT NULL
);

CREATE TABLE discount_rules (
    rule_id     text    PRIMARY KEY,
    type        text    NOT NULL CHECK (type IN ('CAMPAIGN_OVERRIDE','FIRST_ORDER','REPEAT_TIER')),
    params      jsonb   NOT NULL,
    priority    integer NOT NULL,
    active_from timestamptz,
    active_to   timestamptz,
    enabled     boolean NOT NULL DEFAULT true,
    CHECK (active_from IS NULL OR active_to IS NULL OR active_to > active_from)
);

CREATE TABLE campaigns (
    campaign_id      text          PRIMARY KEY,
    budget_total     numeric(14,2) NOT NULL CHECK (budget_total >= 0),
    -- Cannot go negative or exceed the total even if application code has a bug (Phase 5).
    budget_remaining numeric(14,2) NOT NULL CHECK (budget_remaining >= 0 AND budget_remaining <= budget_total),
    per_user_cap     numeric(14,2) NOT NULL CHECK (per_user_cap >= 0),
    status           text          NOT NULL CHECK (status IN ('DRAFT','ACTIVE','PAUSED','ENDED'))
);

CREATE TABLE redemptions (
    redemption_id   uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    -- The unique key is the final safety net against double-spend on client retries (Phase 5).
    idempotency_key text          NOT NULL UNIQUE,
    user_id         text          NOT NULL,
    campaign_id     text          NOT NULL REFERENCES campaigns (campaign_id),
    amount          numeric(14,2) NOT NULL CHECK (amount > 0),
    created_at      timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX redemptions_user_campaign_idx ON redemptions (user_id, campaign_id);

-- Idempotency guard for the Kafka consumer (Phase 4).
CREATE TABLE processed_events (
    event_id     text        PRIMARY KEY,
    processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE experiments (
    experiment_id text    PRIMARY KEY,
    name          text    NOT NULL UNIQUE,
    variants      jsonb   NOT NULL,
    traffic_pct   integer NOT NULL CHECK (traffic_pct BETWEEN 0 AND 100),
    status        text    NOT NULL CHECK (status IN ('DRAFT','RUNNING','STOPPED'))
);

-- One row per user per experiment: the primary key deduplicates exposures (Phase 6).
CREATE TABLE exposure_log (
    user_id       text        NOT NULL,
    experiment_id text        NOT NULL REFERENCES experiments (experiment_id),
    variant       text        NOT NULL,
    ts            timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, experiment_id)
);
