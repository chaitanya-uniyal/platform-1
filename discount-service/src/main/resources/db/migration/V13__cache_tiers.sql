-- Initiative 2, Phase 7: the entitlement cache moves from Redis to Dragonfly, switched by rows like the datastore move
-- (V12). Writes: which tiers receive every fill and eviction. Reads: which users read Dragonfly (hash buckets).

-- 1. The writes. REDIS_ONLY before the move, BOTH while reads move, DRAGONFLY_ONLY after a full traffic cycle.
INSERT INTO migration_settings (setting_key, setting_value) VALUES ('cache-writes', 'REDIS_ONLY');
ALTER TABLE migration_settings ADD CHECK (setting_key <> 'cache-writes'
                                          OR setting_value IN ('REDIS_ONLY', 'BOTH', 'DRAGONFLY_ONLY'));

-- 2. The reads. Nobody reads Dragonfly until this is raised; rollback is 0.
INSERT INTO feature_flags (flag_key, rollout_pct, shadow) VALUES ('cache-dragonfly-reads', 0, false);

-- 3. The invariant, as in V12: every tier that serves reads is written.
--      rollout_pct > 0   needs Dragonfly written (not REDIS_ONLY)
--      rollout_pct < 100 needs Redis written     (not DRAGONFLY_ONLY)
--    So REDIS_ONLY needs 0 and DRAGONFLY_ONLY needs 100, and REDIS_ONLY <-> DRAGONFLY_ONLY is impossible in one step.
--    No parity gate: a cache tier holds copies that expire; its contents are checked by key comparison when Dragonfly
--    replicates Redis (infra/dragonfly/kv.py compare). Each guard reads the other row FOR SHARE (write skew, V12).
CREATE FUNCTION cache_reads_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    writes  text;
    new_pct integer;
BEGIN
    IF TG_OP = 'UPDATE' AND OLD.flag_key IS DISTINCT FROM NEW.flag_key
            AND 'cache-dragonfly-reads' IN (OLD.flag_key, NEW.flag_key) THEN
        RAISE EXCEPTION 'the cache-dragonfly-reads flag cannot be renamed' USING ERRCODE = 'check_violation';
    END IF;
    IF (CASE WHEN TG_OP = 'DELETE' THEN OLD.flag_key ELSE NEW.flag_key END) <> 'cache-dragonfly-reads' THEN
        RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
    END IF;
    SELECT setting_value INTO writes FROM migration_settings WHERE setting_key = 'cache-writes' FOR SHARE;
    new_pct := CASE WHEN TG_OP = 'DELETE' THEN 0 ELSE NEW.rollout_pct END;   -- a missing row means 0 (Flag fallback)
    IF new_pct > 0 AND writes = 'REDIS_ONLY' THEN
        RAISE EXCEPTION 'cache-dragonfly-reads rollout_pct %: Dragonfly is not written under REDIS_ONLY; set cache-writes to BOTH first', new_pct
            USING ERRCODE = 'check_violation';
    END IF;
    IF new_pct < 100 AND writes = 'DRAGONFLY_ONLY' THEN
        RAISE EXCEPTION 'cache-dragonfly-reads rollout_pct %: Redis is not written under DRAGONFLY_ONLY; set cache-writes to BOTH first', new_pct
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN CASE WHEN TG_OP = 'DELETE' THEN OLD ELSE NEW END;
END
$$;
CREATE TRIGGER cache_reads_guard BEFORE INSERT OR UPDATE OR DELETE ON feature_flags
    FOR EACH ROW EXECUTE FUNCTION cache_reads_guard();

CREATE FUNCTION cache_writes_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    pct integer;
BEGIN
    IF NEW.setting_key <> 'cache-writes' THEN
        RETURN NEW;
    END IF;
    SELECT rollout_pct INTO pct FROM feature_flags WHERE flag_key = 'cache-dragonfly-reads' FOR SHARE;
    pct := coalesce(pct, 0);
    IF NEW.setting_value = 'REDIS_ONLY' AND pct > 0 THEN
        RAISE EXCEPTION 'REDIS_ONLY would stop writing Dragonfly while cache-dragonfly-reads is at rollout_pct %; set it to 0 first', pct
            USING ERRCODE = 'check_violation';
    END IF;
    IF NEW.setting_value = 'DRAGONFLY_ONLY' AND pct < 100 THEN
        RAISE EXCEPTION 'DRAGONFLY_ONLY would stop writing Redis while cache-dragonfly-reads is at rollout_pct %; move reads to 100 first', pct
            USING ERRCODE = 'check_violation';
    END IF;
    -- Entering BOTH starts writing a tier that was NOT written until now (Dragonfly from REDIS_ONLY, Redis from
    -- DRAGONFLY_ONLY). It may hold entries older than evictions it missed, and from BOTH it may be read. The database
    -- cannot see the tier, so the operator states it in the same transaction:
    --   SET LOCAL cache.target_fresh = 'replica'   it replicated the written tier until now (Dragonfly, REPLICAOF redis)
    --   SET LOCAL cache.target_fresh = 'flushed'   it was emptied
    IF NEW.setting_value = 'BOTH' AND (TG_OP = 'INSERT' OR OLD.setting_value <> 'BOTH')
            AND coalesce(current_setting('cache.target_fresh', true), '') NOT IN ('replica', 'flushed') THEN
        RAISE EXCEPTION 'cache-writes BOTH starts writing a tier that missed every eviction until now; state that it is fresh in the same transaction: SET LOCAL cache.target_fresh = replica or flushed'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER cache_writes_guard BEFORE INSERT OR UPDATE ON migration_settings
    FOR EACH ROW EXECUTE FUNCTION cache_writes_guard();

-- A TRUNCATE drops the flag row (= 0%): refuse it while Redis is not written.
CREATE FUNCTION feature_flags_truncate_cache_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    writes text;
BEGIN
    SELECT setting_value INTO writes FROM migration_settings WHERE setting_key = 'cache-writes' FOR SHARE;
    IF writes = 'DRAGONFLY_ONLY' THEN
        RAISE EXCEPTION 'feature_flags cannot be truncated under DRAGONFLY_ONLY (cache reads would fall back to Redis, which is not written)'
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER feature_flags_truncate_cache_guard BEFORE TRUNCATE ON feature_flags
    FOR EACH STATEMENT EXECUTE FUNCTION feature_flags_truncate_cache_guard();
