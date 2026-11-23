-- Per-user running spend per campaign (ADR 0008). One row per (user, campaign) lets the per-user cap be enforced
-- with a single conditional upsert, instead of a racy SUM over redemptions.
CREATE TABLE user_campaign_spend (
    user_id     text          NOT NULL,
    campaign_id text          NOT NULL REFERENCES campaigns (campaign_id),
    spent       numeric(14,2) NOT NULL CHECK (spent >= 0),
    PRIMARY KEY (user_id, campaign_id)
);
