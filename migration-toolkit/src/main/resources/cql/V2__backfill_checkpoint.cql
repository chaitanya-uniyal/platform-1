-- Backfill progress (Initiative 2, Phase 3): one row per backfill job. Written after every page, only once the page's
-- writes were acknowledged, so a crash replays at most one page (harmless: entitlement writes are idempotent).
--
-- owner is the run that holds the job. Every update is a compare-and-set (UPDATE ... IF owner = <me>, a lightweight
-- transaction): a second instance that takes the job over changes owner, and the first one's next checkpoint fails,
-- so it stops instead of the two fighting over last_key (fencing). One LWT per page (~1 ms) is cheap next to a page.
-- This table is NOT written with USING TIMESTAMP = version: that rule belongs to entitlements only.
CREATE TABLE IF NOT EXISTS ${keyspace}.backfill_checkpoint (
    job_id      text PRIMARY KEY,
    owner       text,
    last_key    text,
    rows_copied bigint,
    pages       bigint,
    status      text,
    updated_at  timestamp
) WITH comment = 'backfill progress; updates are compare-and-set on owner';
