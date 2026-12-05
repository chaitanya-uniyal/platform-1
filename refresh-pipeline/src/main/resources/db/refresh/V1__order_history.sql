-- Initiative 3a, Phase 1. The order history the refresh pipeline recomputes every entitlement from.
-- In production this is the order service's data (a read replica or a warehouse export). There is no order service
-- here, so the pipeline owns a SYNTHETIC copy in its own schema; discount-service never reads it.
--
-- One row per order, keyed by user: a user's orders sit together in the primary-key index, so a shard (a range of
-- user_id) is one index range scan. An unlinked guest order has no user_id and is not here: linking it to an account
-- is what puts it into a user's history (and emits a fresh state change, ADR 0001), so there is no "linked" flag.
CREATE TABLE refresh.order_history (
    user_id       text        NOT NULL,
    order_seq     integer     NOT NULL CHECK (order_seq >= 1),      -- 1 = the user's first order
    status        text        NOT NULL CHECK (status IN ('PLACED', 'CANCELLED', 'REFUNDED')),
    placed_at     timestamptz NOT NULL,
    -- The user's order-state version right after this order's latest change: the same counter the orders.placed
    -- events carry (one step per placement, cancellation or refund). max(state_version) over a user's orders is the
    -- version of the entitlement the history implies, which the refresh write compares with the stored one.
    state_version bigint      NOT NULL CHECK (state_version >= 1),
    PRIMARY KEY (user_id, order_seq)
);
