-- Phase 8: put the switches back to a known state before every load run (the pgdata volume persists, and earlier
-- demos change these rows). Then flush Redis separately (SQL changes do not evict cached entitlements).
\set ON_ERROR_STOP on
UPDATE feature_flags SET rollout_pct = 100, shadow = false WHERE flag_key = 'precomputed-read-path';
UPDATE experiments SET status = 'STOPPED' WHERE status = 'RUNNING';
SELECT flag_key, rollout_pct, shadow FROM feature_flags;
SELECT count(*) AS running_experiments FROM experiments WHERE status = 'RUNNING';
