-- Users the platform knows about (ADR 0006). An order event for an unknown user is parked on the retry
-- topic instead of being dropped, because the registration may simply not have been processed yet.
CREATE TABLE known_users (
    user_id    text        PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT now()
);
