-- Backfill resume point (Initiative 2, Phase 8). The failure drill killed ScyllaDB mid-backfill: the checkpoint row
-- survived, but 46 entitlement writes that ScyllaDB had ACKNOWLEDGED before it were lost (commitlog_sync: periodic, an
-- acknowledged write reaches disk within commitlog_sync_period_in_ms, 10 s), and the resume started after them: a gap.
-- An acknowledgement is not durability. So a run also records a SAFE point: the newest checkpointed position that is
-- older than backfill.durability-window, whose writes have been synced. A resume starts from the safe point and
-- re-copies the pages after it (harmless: USING TIMESTAMP = version). last_key stays the progress report.
-- A row written before V3 has no safe point: its resume starts from last_key, as before.
ALTER TABLE ${keyspace}.backfill_checkpoint ADD (safe_key text, safe_rows_copied bigint, safe_pages bigint);
