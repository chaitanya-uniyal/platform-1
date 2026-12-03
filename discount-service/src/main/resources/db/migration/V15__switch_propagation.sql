-- Initiative 2 completion audit, found by drill 5: a strategy change reaches each instance only after its cached value
-- is refreshed ("about 5 s, not a hard bound": stale-while-revalidate every strategy-refresh-after, plus the gap to
-- the next use). In that gap an instance still applies the OLD strategy. Two V14 rules assumed the change was instant:
--   1. "Behind" ended with a PASS that started after the strategy left NEW_ONLY. An instance still on NEW_ONLY may skip
--      PostgreSQL for a few more seconds; a scan that already passed that user cannot see the miss. Now the PASS must
--      start at least switch-propagation after the change.
--   2. A snapshot taken right after NEW_ONLY could be overtaken by a late DUAL_NEW_PRIMARY write (drill 5 run-1: one
--      event). decommission-delete would then refuse (the table no longer equals the file): safe but wasted. Now a
--      snapshot waits switch-propagation after NEW_ONLY.
-- 30 s: six refresh periods; the longest measured switch was 5.2 s (I2 Phase 8, drill 4).
INSERT INTO migration_settings (setting_key, setting_value) VALUES ('switch-propagation', '30 seconds');
ALTER TABLE migration_settings ADD CHECK (CASE WHEN setting_key = 'switch-propagation'
                                          THEN setting_value::interval >= interval '0' ELSE true END);

CREATE OR REPLACE FUNCTION old_store_caught_up() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    propagation interval;
BEGIN
    IF NEW.verdict = 'PASS' THEN
        SELECT setting_value::interval INTO propagation FROM migration_settings WHERE setting_key = 'switch-propagation';
        UPDATE old_store_state SET behind_since = NULL, written_again_at = NULL
         WHERE written_again_at IS NOT NULL AND written_again_at + propagation <= NEW.started_at AND deleted_at IS NULL;
    END IF;
    RETURN NULL;
END
$$;

CREATE OR REPLACE FUNCTION old_store_snapshots_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy    text;
    retention   interval;
    propagation interval;
    since       timestamptz;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT setting_value INTO strategy FROM migration_settings
         WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
        IF strategy IS DISTINCT FROM 'NEW_ONLY' THEN
            RAISE EXCEPTION 'a snapshot of the old store is taken under NEW_ONLY only (now %): under any other strategy PostgreSQL is still written',
                strategy USING ERRCODE = 'check_violation';
        END IF;
        SELECT setting_value::interval INTO propagation FROM migration_settings WHERE setting_key = 'switch-propagation';
        SELECT strategy_since INTO since FROM old_store_state;
        IF now() < since + propagation THEN
            RAISE EXCEPTION 'NEW_ONLY since %: instances may still write PostgreSQL until % (switch-propagation %); snapshot after that',
                since, since + propagation, propagation USING ERRCODE = 'check_violation';
        END IF;
        SELECT setting_value::interval INTO retention FROM migration_settings WHERE setting_key = 'old-store-snapshot-retention';
        NEW.taken_at := now();
        NEW.retain_until := now() + retention;
        NEW.purged_at := NULL;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'snapshot % is a record and cannot be deleted; purge it (decommission-purge)', OLD.snapshot_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.purged_at IS NOT NULL OR NEW.purged_at IS NULL
            OR (NEW.taken_at, NEW.location, NEW.row_count, NEW.max_version, NEW.sha256, NEW.bytes, NEW.retain_until)
               IS DISTINCT FROM (OLD.taken_at, OLD.location, OLD.row_count, OLD.max_version, OLD.sha256, OLD.bytes, OLD.retain_until) THEN
        RAISE EXCEPTION 'snapshot %: the only change allowed is purging it once', OLD.snapshot_id USING ERRCODE = 'check_violation';
    END IF;
    IF now() < OLD.retain_until THEN
        RAISE EXCEPTION 'snapshot % is kept until % (old-store-snapshot-retention when it was taken)', OLD.snapshot_id, OLD.retain_until
            USING ERRCODE = 'check_violation';
    END IF;
    NEW.purged_at := now();
    RETURN NEW;
END
$$;
