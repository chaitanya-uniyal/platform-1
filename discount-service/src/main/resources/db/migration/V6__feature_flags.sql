-- Phase 7. Rollout switches as data: changing a row is the rollout, and the rollback is changing it back (no deploy).
--   rollout_pct: share of users (by hash bucket, 0-100) served by the new path.
--   shadow:      for users NOT in the rollout, also compute the new path in the background and count disagreements.
CREATE TABLE feature_flags (
    flag_key    text        PRIMARY KEY,
    rollout_pct integer     NOT NULL CHECK (rollout_pct BETWEEN 0 AND 100),
    shadow      boolean     NOT NULL DEFAULT false,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

-- The precomputed read path (Phases 2-6) is what this service already runs, so it starts at 100%.
-- A rollout rehearsal sets it to 0 with shadow on, then ramps it up (see HANDBOOK, Phase 7).
INSERT INTO feature_flags (flag_key, rollout_pct, shadow) VALUES ('precomputed-read-path', 100, false);
