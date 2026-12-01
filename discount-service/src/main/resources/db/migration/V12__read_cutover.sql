-- Initiative 2, Phase 6: read cutover. Reads move to ScyllaDB user by user (feature flag 'new-store-reads', hash
-- buckets like every rollout flag); rollback is rollout_pct = 0. The database refuses the unsafe steps, so no client
-- can skip the rules (psql, a script, a future admin API alike).

-- 1. The parity gate's evidence: every finished parity-scan (migration-toolkit) records its verdict here. A scan that
--    crashed records nothing, so it can never open the gate.
CREATE TABLE parity_scan_runs (
    run_id      bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    started_at  timestamptz NOT NULL,
    finished_at timestamptz NOT NULL,
    verdict     text        NOT NULL CHECK (verdict IN ('PASS', 'FAIL')),
    keys_old    bigint      NOT NULL CHECK (keys_old >= 0),
    keys_new    bigint      NOT NULL CHECK (keys_new >= 0),
    mismatches  bigint      NOT NULL CHECK (mismatches >= 0),
    unchecked   bigint      NOT NULL CHECK (unchecked >= 0),
    keyspace    text        NOT NULL,
    report      text        NOT NULL,                     -- the scan's RESULT line, for a person reading the table
    CHECK (finished_at >= started_at),
    CHECK ((verdict = 'PASS') = (mismatches = 0 AND unchecked = 0))
);
CREATE INDEX parity_scan_runs_finished_idx ON parity_scan_runs (finished_at);

-- How recent the last scan must be for a cutover step. Data, like the strategy: changeable without a deploy, audited.
INSERT INTO migration_settings (setting_key, setting_value) VALUES ('parity-gate-max-age', '1 hour');
-- CASE, not OR: PostgreSQL does not promise to evaluate OR left to right, and 'OLD_ONLY'::interval would raise.
ALTER TABLE migration_settings ADD CHECK (CASE WHEN setting_key = 'parity-gate-max-age' THEN setting_value::interval > interval '0' ELSE true END);

-- 2. The read cutover flag. Nobody reads ScyllaDB until it is raised.
INSERT INTO feature_flags (flag_key, rollout_pct, shadow) VALUES ('new-store-reads', 0, false);

-- 3. The invariant both guards enforce: every store that serves reads is written.
--      rollout_pct > 0   needs a strategy that writes ScyllaDB  (not OLD_ONLY)
--      rollout_pct < 100 needs a strategy that writes PostgreSQL (not NEW_ONLY)
--    Plus the parity gate: raising rollout_pct needs the latest finished parity-scan to be a PASS within the max age.
--    Lowering it (the rollback) needs no scan.
--
--    Each guard reads the OTHER table's row with FOR SHARE. Without that lock, a strategy change and a percentage
--    change sent at the same time would each check the other's old value and both pass (write skew: NEW_ONLY with
--    half the reads still on PostgreSQL; ReadCutoverGuardIT shows it). With it, the second waits for the first's
--    row lock, and READ COMMITTED then re-reads the committed row (REPEATABLE READ raises a serialization failure).

CREATE FUNCTION new_store_reads_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy  text;
    new_pct   integer;
    old_pct   integer;
    max_age   interval;
    last_scan parity_scan_runs%ROWTYPE;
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
CREATE TRIGGER new_store_reads_guard BEFORE INSERT OR UPDATE OR DELETE ON feature_flags
    FOR EACH ROW EXECUTE FUNCTION new_store_reads_guard();

CREATE FUNCTION write_strategy_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    pct integer;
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
    RETURN NEW;
END
$$;
CREATE TRIGGER write_strategy_guard BEFORE INSERT OR UPDATE ON migration_settings
    FOR EACH ROW EXECUTE FUNCTION write_strategy_guard();

-- A TRUNCATE fires no row trigger and would drop the flag row (= 0%): refuse it while PostgreSQL is not written.
CREATE FUNCTION feature_flags_truncate_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy text;
BEGIN
    SELECT setting_value INTO strategy FROM migration_settings
     WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
    IF strategy = 'NEW_ONLY' THEN
        RAISE EXCEPTION 'feature_flags cannot be truncated under NEW_ONLY (reads would fall back to PostgreSQL, which is not written)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER feature_flags_truncate_guard BEFORE TRUNCATE ON feature_flags
    FOR EACH STATEMENT EXECUTE FUNCTION feature_flags_truncate_guard();
