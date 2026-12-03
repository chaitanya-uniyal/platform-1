-- Initiative 2 completion audit: the plan's last two migration steps, as rules the database enforces (like V12, V13).
--   Step 7. "Flip the source of truth. Writes now go to the new store first. Reverse dual-writing continues for a
--           safety window."  -> NEW_ONLY only from DUAL_NEW_PRIMARY, held for flip-safety-window, with a parity-scan
--           PASS that started after the flip.
--   Step 8. "Decommission. Stop writes to the old store, keep a snapshot for a defined period, then delete."
--           -> PostgreSQL's entitlements may be deleted (TRUNCATE) only under NEW_ONLY, after a verified snapshot taken
--           while nothing wrote them; the snapshot is kept for old-store-snapshot-retention; until it is purged the
--           way back is a restore.
-- Also closed: a rollback from NEW_ONLY served stale rows (PostgreSQL misses every write made under NEW_ONLY), and the
-- switch rows could be deleted (a newly started instance then falls back to OLD_ONLY / REDIS_ONLY).

-- 1. Two durations, as data (changeable without a deploy, audited by V11).
--    24 hours: one full daily traffic cycle with ScyllaDB as the source of truth while PostgreSQL still gets every
--    write. 30 days: one monthly cycle (billing, reports) in which someone may find a problem that needs the old rows.
INSERT INTO migration_settings (setting_key, setting_value) VALUES
    ('flip-safety-window', '24 hours'),
    ('old-store-snapshot-retention', '30 days');
ALTER TABLE migration_settings ADD CHECK (CASE WHEN setting_key IN ('flip-safety-window', 'old-store-snapshot-retention')
                                          THEN setting_value::interval > interval '0' ELSE true END);

-- 2. What the guards must remember about PostgreSQL's entitlements. One row, written only by the guards (and by a
--    restore, which may clear deleted_at once the rows are back).
CREATE TABLE old_store_state (
    singleton        boolean     PRIMARY KEY DEFAULT true CHECK (singleton),
    strategy_since   timestamptz NOT NULL,   -- when the current write strategy took effect
    behind_since     timestamptz,            -- PostgreSQL stopped being written (NEW_ONLY) and is not proven current since
    written_again_at timestamptz,            -- the strategy left NEW_ONLY: PostgreSQL gets writes again, still behind
    deleted_at       timestamptz,            -- the rows were deleted (decommission); only NEW_ONLY until a restore
    deleted_snapshot bigint,                 -- the snapshot that holds them
    CHECK ((deleted_at IS NULL) = (deleted_snapshot IS NULL)),
    CHECK (written_again_at IS NULL OR behind_since IS NOT NULL),
    CHECK (deleted_at IS NULL OR behind_since IS NOT NULL)
);
INSERT INTO old_store_state (strategy_since, behind_since)
SELECT coalesce((SELECT max(changed_at) FROM config_audit
                  WHERE table_name = 'migration_settings' AND new_row ->> 'setting_key' = 'entitlement-write-strategy'), now()),
       CASE WHEN s.setting_value = 'NEW_ONLY' THEN now() END
  FROM migration_settings s WHERE s.setting_key = 'entitlement-write-strategy';

-- 3. Snapshots of PostgreSQL's entitlements (files written by migration-toolkit's decommission-snapshot). A row exists
--    only for a snapshot that was read back and compared with the table, in the same transaction that wrote it.
CREATE TABLE old_store_snapshots (
    snapshot_id  bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    taken_at     timestamptz NOT NULL,
    location     text        NOT NULL,          -- the file, as the machine that took it sees it
    row_count    bigint      NOT NULL CHECK (row_count >= 0),
    max_version  bigint,
    sha256       text        NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    bytes        bigint      NOT NULL CHECK (bytes > 0),
    retain_until timestamptz NOT NULL,
    purged_at    timestamptz,                   -- the file was deleted: no way back from here
    CHECK (purged_at IS NULL OR purged_at >= retain_until)
);

-- 4. Guards.

-- 4a. The write strategy (replaces V12's function: its two checks are unchanged, steps 7 and 8 are added).
CREATE OR REPLACE FUNCTION write_strategy_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    pct       integer;
    previous  text;
    st        old_store_state%ROWTYPE;
    win       interval;
    max_age   interval;
    last_scan parity_scan_runs%ROWTYPE;
BEGIN
    IF NEW.setting_key <> 'entitlement-write-strategy' THEN
        RETURN NEW;
    END IF;
    SELECT rollout_pct INTO pct FROM feature_flags WHERE flag_key = 'new-store-reads' FOR SHARE;
    pct := coalesce(pct, 0);
    IF NEW.setting_value = 'OLD_ONLY' AND pct > 0 THEN
        RAISE EXCEPTION 'OLD_ONLY would stop writing ScyllaDB while new-store-reads is at rollout_pct %; set it to 0 first', pct
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.setting_value = 'NEW_ONLY' AND pct < 100 THEN
        RAISE EXCEPTION 'NEW_ONLY would stop writing PostgreSQL while new-store-reads is at rollout_pct %; cut reads over to 100 first', pct
            USING ERRCODE = 'check_violation';
    END IF;

    previous := CASE WHEN TG_OP = 'UPDATE' THEN OLD.setting_value END;
    IF previous IS NOT DISTINCT FROM NEW.setting_value THEN
        RETURN NEW;                                   -- not a change: nothing to check, the clock keeps running
    END IF;
    SELECT * INTO st FROM old_store_state FOR UPDATE;

    IF st.deleted_at IS NOT NULL THEN
        RAISE EXCEPTION '% would write or read PostgreSQL''s entitlements, which were deleted at % (snapshot %); restore them first (decommission-restore)',
            NEW.setting_value, st.deleted_at, st.deleted_snapshot USING ERRCODE = 'check_violation';
    END IF;

    IF NEW.setting_value = 'NEW_ONLY' THEN
        IF previous IS DISTINCT FROM 'DUAL_NEW_PRIMARY' THEN
            RAISE EXCEPTION 'NEW_ONLY from %: flip the source of truth first (DUAL_NEW_PRIMARY) and keep it for flip-safety-window',
                coalesce(previous, 'no strategy') USING ERRCODE = 'check_violation';
        END IF;
        SELECT setting_value::interval INTO win FROM migration_settings WHERE setting_key = 'flip-safety-window';
        IF now() < st.strategy_since + win THEN
            RAISE EXCEPTION 'NEW_ONLY: DUAL_NEW_PRIMARY since %, and the safety window is %; allowed from %',
                st.strategy_since, win, st.strategy_since + win USING ERRCODE = 'check_violation';
        END IF;
        SELECT setting_value::interval INTO max_age FROM migration_settings WHERE setting_key = 'parity-gate-max-age';
        SELECT * INTO last_scan FROM parity_scan_runs ORDER BY finished_at DESC, run_id DESC LIMIT 1;
        IF last_scan.run_id IS NULL THEN
            RAISE EXCEPTION 'NEW_ONLY: no parity-scan has finished; run parity-scan first' USING ERRCODE = 'check_violation';
        END IF;
        IF last_scan.verdict <> 'PASS' THEN
            RAISE EXCEPTION 'NEW_ONLY: the latest parity-scan (run %, finished %) is a FAIL', last_scan.run_id, last_scan.finished_at
                USING ERRCODE = 'check_violation';
        END IF;
        IF last_scan.started_at < st.strategy_since THEN
            RAISE EXCEPTION 'NEW_ONLY: the latest parity-scan PASS (run %) started before DUAL_NEW_PRIMARY (%), so it did not check the reverse dual writes',
                last_scan.run_id, st.strategy_since USING ERRCODE = 'check_violation';
        END IF;
        IF last_scan.finished_at < now() - max_age THEN
            RAISE EXCEPTION 'NEW_ONLY: the latest parity-scan PASS (run %, finished %) is older than %', last_scan.run_id,
                last_scan.finished_at, max_age USING ERRCODE = 'check_violation';
        END IF;
        -- From now on PostgreSQL misses writes. Keep the EARLIEST time if it was already behind.
        UPDATE old_store_state SET strategy_since = now(), behind_since = coalesce(behind_since, now()), written_again_at = NULL;
    ELSE
        UPDATE old_store_state SET strategy_since = now(),
               written_again_at = CASE WHEN previous = 'NEW_ONLY' THEN now() ELSE written_again_at END;
    END IF;
    RETURN NEW;
END
$$;

-- 4b. The read cutover flag (replaces V12's function; one check added: reads may go back to PostgreSQL only once it is
--     proven current after NEW_ONLY).
CREATE OR REPLACE FUNCTION new_store_reads_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy  text;
    new_pct   integer;
    old_pct   integer;
    max_age   interval;
    last_scan parity_scan_runs%ROWTYPE;
    st        old_store_state%ROWTYPE;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.flag_key IS DISTINCT FROM NEW.flag_key
            AND 'new-store-reads' IN (OLD.flag_key, NEW.flag_key) THEN
        RAISE EXCEPTION 'the new-store-reads flag cannot be renamed' USING ERRCODE = 'check_violation';
    END IF;
    IF (CASE WHEN TG_OP = 'DELETE' THEN OLD.flag_key ELSE NEW.flag_key END) <> 'new-store-reads' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;

    SELECT setting_value INTO strategy FROM migration_settings
     WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
    old_pct := CASE WHEN TG_OP = 'INSERT' THEN 0 ELSE OLD.rollout_pct END;
    new_pct := CASE WHEN TG_OP = 'DELETE' THEN 0 ELSE NEW.rollout_pct END;   -- a missing row means 0 (Flag fallback)

    IF new_pct > 0 AND strategy = 'OLD_ONLY' THEN
        RAISE EXCEPTION 'new-store-reads rollout_pct %: ScyllaDB is not written under OLD_ONLY; switch to DUAL_OLD_PRIMARY first', new_pct
            USING ERRCODE = 'check_violation';
    END IF;
    IF new_pct < 100 AND strategy = 'NEW_ONLY' THEN
        RAISE EXCEPTION 'new-store-reads rollout_pct %: PostgreSQL is not written under NEW_ONLY; switch to DUAL_NEW_PRIMARY first', new_pct
            USING ERRCODE = 'check_violation';
    END IF;
    IF new_pct < 100 THEN
        SELECT * INTO st FROM old_store_state FOR SHARE;
        IF st.behind_since IS NOT NULL THEN
            RAISE EXCEPTION 'new-store-reads rollout_pct %: PostgreSQL missed the writes made under NEW_ONLY (from %); it is written again since %: run reconcile, then a parity-scan that PASSes',
                new_pct, st.behind_since, st.written_again_at USING ERRCODE = 'check_violation';
        END IF;
    END IF;

    IF new_pct > old_pct THEN
        SELECT setting_value::interval INTO max_age FROM migration_settings WHERE setting_key = 'parity-gate-max-age';
        SELECT * INTO last_scan FROM parity_scan_runs ORDER BY finished_at DESC, run_id DESC LIMIT 1;
        IF last_scan.run_id IS NULL THEN
            RAISE EXCEPTION 'new-store-reads rollout_pct % -> %: no parity-scan has finished; run parity-scan first', old_pct, new_pct
                USING ERRCODE = 'check_violation';
        END IF;
        IF last_scan.verdict <> 'PASS' THEN
            RAISE EXCEPTION 'new-store-reads rollout_pct % -> %: the latest parity-scan (run %, finished %) is a FAIL', old_pct, new_pct,
                last_scan.run_id, last_scan.finished_at USING ERRCODE = 'check_violation';
        END IF;
        IF last_scan.finished_at < now() - max_age THEN
            RAISE EXCEPTION 'new-store-reads rollout_pct % -> %: the latest parity-scan PASS (run %, finished %) is older than %', old_pct,
                new_pct, last_scan.run_id, last_scan.finished_at, max_age USING ERRCODE = 'check_violation';
        END IF;
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;

-- 4c. The evidence that ends "behind": a PASS that started after PostgreSQL was written again. Remembered (the state
--     is cleared), so a later FAIL cannot take the rollback away while PostgreSQL is written.
CREATE FUNCTION old_store_caught_up() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.verdict = 'PASS' THEN
        UPDATE old_store_state SET behind_since = NULL, written_again_at = NULL
         WHERE written_again_at IS NOT NULL AND written_again_at <= NEW.started_at AND deleted_at IS NULL;
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER old_store_caught_up AFTER INSERT ON parity_scan_runs FOR EACH ROW EXECUTE FUNCTION old_store_caught_up();

-- 4d. The switch rows: no delete, no rename, no truncate. A missing row is a load failure for running instances (they
--     keep their value), but a newly started instance falls back to the pre-migration value (OLD_ONLY, REDIS_ONLY);
--     a missing parity-gate-max-age would make the gate compare with NULL and never refuse.
CREATE FUNCTION migration_settings_rows_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'migration setting % cannot be deleted (instances started later would fall back to the pre-migration value); update it instead',
            OLD.setting_key USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.setting_key <> NEW.setting_key THEN
        RAISE EXCEPTION 'migration setting % cannot be renamed', OLD.setting_key USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER migration_settings_rows_guard BEFORE UPDATE OR DELETE ON migration_settings
    FOR EACH ROW EXECUTE FUNCTION migration_settings_rows_guard();

CREATE FUNCTION refuse_truncate() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% cannot be truncated', TG_TABLE_NAME USING ERRCODE = 'check_violation';
END
$$;
CREATE TRIGGER migration_settings_no_truncate BEFORE TRUNCATE ON migration_settings
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_truncate();
CREATE TRIGGER old_store_state_no_truncate BEFORE TRUNCATE ON old_store_state
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_truncate();
CREATE TRIGGER old_store_snapshots_no_truncate BEFORE TRUNCATE ON old_store_snapshots
    FOR EACH STATEMENT EXECUTE FUNCTION refuse_truncate();

-- 4e. old_store_state is the guards' memory. A client may only do what a restore does: clear deleted_at once every row
--     of the snapshot is back. pg_trigger_depth() = 1 means the statement came from a client, not from a guard.
CREATE FUNCTION old_store_state_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    snap  old_store_snapshots%ROWTYPE;
    n     bigint;
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'old_store_state cannot be deleted' USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.deleted_at IS NOT NULL AND NEW.deleted_at IS NULL THEN
        SELECT * INTO snap FROM old_store_snapshots WHERE snapshot_id = OLD.deleted_snapshot;
        SELECT count(*) INTO n FROM entitlements;
        IF snap.purged_at IS NOT NULL OR n <> snap.row_count THEN
            RAISE EXCEPTION 'a restore needs snapshot %''s % rows back in entitlements (there are %)', snap.snapshot_id, snap.row_count, n
                USING ERRCODE = 'check_violation';
        END IF;
        IF pg_trigger_depth() = 1 AND (NEW.strategy_since, NEW.behind_since, NEW.written_again_at)
                IS DISTINCT FROM (OLD.strategy_since, OLD.behind_since, OLD.written_again_at) THEN
            RAISE EXCEPTION 'a restore clears deleted_at and deleted_snapshot only' USING ERRCODE = 'check_violation';
        END IF;
        RETURN NEW;
    END IF;
    IF pg_trigger_depth() = 1 THEN
        RAISE EXCEPTION 'old_store_state is kept by the migration guards; a client may only clear deleted_at after a restore'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER old_store_state_guard BEFORE UPDATE OR DELETE ON old_store_state
    FOR EACH ROW EXECUTE FUNCTION old_store_state_guard();

-- 4f. A snapshot is recorded only while nothing writes PostgreSQL (NEW_ONLY), so it holds its final state. Its times
--     come from the database; its retention is fixed when it is taken; it is a record, never deleted; the only change
--     is purging it, which the CHECK above allows only after retain_until.
CREATE FUNCTION old_store_snapshots_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy  text;
    retention interval;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT setting_value INTO strategy FROM migration_settings
         WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
        IF strategy IS DISTINCT FROM 'NEW_ONLY' THEN
            RAISE EXCEPTION 'a snapshot of the old store is taken under NEW_ONLY only (now %): under any other strategy PostgreSQL is still written',
                strategy USING ERRCODE = 'check_violation';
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
CREATE TRIGGER old_store_snapshots_guard BEFORE INSERT OR UPDATE OR DELETE ON old_store_snapshots
    FOR EACH ROW EXECUTE FUNCTION old_store_snapshots_guard();

-- 4g. Deleting PostgreSQL's entitlements (TRUNCATE; a DELETE without WHERE is not guarded: a row trigger on 5.6
--     million rows, Open issues).
--       OLD_ONLY:          allowed (before the migration the table is the seed's business: seed --seed.replace=true).
--       DUAL_*:            refused (PostgreSQL is written and may serve reads).
--       NEW_ONLY:          needs a snapshot, not purged, taken since PostgreSQL stopped being written, holding exactly
--                          as many rows as the table; records the deletion, which locks the strategy at NEW_ONLY.
CREATE FUNCTION entitlements_truncate_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy text;
    st       old_store_state%ROWTYPE;
    snap     old_store_snapshots%ROWTYPE;
    n        bigint;
BEGIN
    SELECT setting_value INTO strategy FROM migration_settings WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
    IF strategy = 'OLD_ONLY' THEN
        RETURN NULL;
    END IF;
    IF strategy <> 'NEW_ONLY' THEN
        RAISE EXCEPTION 'entitlements cannot be truncated under %: PostgreSQL is still written and may serve reads', strategy
            USING ERRCODE = 'check_violation';
    END IF;
    SELECT * INTO st FROM old_store_state FOR UPDATE;
    IF st.deleted_at IS NOT NULL THEN
        RETURN NULL;                                   -- already deleted: nothing more to record
    END IF;
    SELECT * INTO snap FROM old_store_snapshots
     WHERE purged_at IS NULL AND taken_at >= st.behind_since ORDER BY taken_at DESC, snapshot_id DESC LIMIT 1;
    IF snap.snapshot_id IS NULL THEN
        RAISE EXCEPTION 'entitlements cannot be deleted: no snapshot was taken since PostgreSQL stopped being written (%); run decommission-snapshot first',
            st.behind_since USING ERRCODE = 'check_violation';
    END IF;
    SELECT count(*) INTO n FROM entitlements;
    IF n <> snap.row_count THEN
        RAISE EXCEPTION 'entitlements cannot be deleted: it holds % rows, snapshot % holds %: it changed after the snapshot',
            n, snap.snapshot_id, snap.row_count USING ERRCODE = 'check_violation';
    END IF;
    UPDATE old_store_state SET deleted_at = now(), deleted_snapshot = snap.snapshot_id;
    RETURN NULL;
END
$$;
CREATE TRIGGER entitlements_truncate_guard BEFORE TRUNCATE ON entitlements
    FOR EACH STATEMENT EXECUTE FUNCTION entitlements_truncate_guard();
