-- Open-issue sweep. The platform's switches are rows changed by SQL (no admin API): the write strategy, the rollout
-- flags, experiments, rules and campaigns. Until now nothing recorded who changed what, or why.

-- 1. An audit trail, written by triggers, so no client can skip it (psql, a script, a future admin API alike).
--    "Why" is optional: set it in the same transaction with  SET LOCAL audit.reason = 'canary 10% -> 50%, ticket 123'.
CREATE TABLE config_audit (
    audit_id    bigint      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    table_name  text        NOT NULL,
    operation   text        NOT NULL,                       -- INSERT, UPDATE, DELETE
    old_row     jsonb,
    new_row     jsonb,
    changed_by  text        NOT NULL DEFAULT current_user,   -- the database role
    application text        NOT NULL DEFAULT current_setting('application_name'),
    reason      text        DEFAULT nullif(current_setting('audit.reason', true), ''),
    changed_at  timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX config_audit_table_time_idx ON config_audit (table_name, changed_at);

CREATE FUNCTION audit_config_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO config_audit (table_name, operation, old_row, new_row)
    VALUES (TG_TABLE_NAME, TG_OP,
            CASE WHEN TG_OP <> 'INSERT' THEN to_jsonb(OLD) END,
            CASE WHEN TG_OP <> 'DELETE' THEN to_jsonb(NEW) END);
    RETURN NULL;   -- AFTER trigger: the result is ignored
END
$$;

CREATE TRIGGER migration_settings_audit AFTER INSERT OR UPDATE OR DELETE ON migration_settings
    FOR EACH ROW EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER feature_flags_audit AFTER INSERT OR UPDATE OR DELETE ON feature_flags
    FOR EACH ROW EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER experiments_audit AFTER INSERT OR UPDATE OR DELETE ON experiments
    FOR EACH ROW EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER discount_rules_audit AFTER INSERT OR UPDATE OR DELETE ON discount_rules
    FOR EACH ROW EXECUTE FUNCTION audit_config_change();
-- Campaigns: edits and pauses, NOT the budget spending (budget_remaining changes on every redemption).
CREATE TRIGGER campaigns_audit_insert_delete AFTER INSERT OR DELETE ON campaigns
    FOR EACH ROW EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER campaigns_audit_update AFTER UPDATE ON campaigns
    FOR EACH ROW WHEN (OLD.budget_total IS DISTINCT FROM NEW.budget_total OR OLD.per_user_cap IS DISTINCT FROM NEW.per_user_cap
                       OR OLD.status IS DISTINCT FROM NEW.status OR OLD.campaign_id IS DISTINCT FROM NEW.campaign_id)
    EXECUTE FUNCTION audit_config_change();

-- A TRUNCATE fires no row trigger: record it as one statement (OLD and NEW are NULL there).
CREATE TRIGGER migration_settings_audit_truncate AFTER TRUNCATE ON migration_settings FOR EACH STATEMENT EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER feature_flags_audit_truncate AFTER TRUNCATE ON feature_flags FOR EACH STATEMENT EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER experiments_audit_truncate AFTER TRUNCATE ON experiments FOR EACH STATEMENT EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER discount_rules_audit_truncate AFTER TRUNCATE ON discount_rules FOR EACH STATEMENT EXECUTE FUNCTION audit_config_change();
CREATE TRIGGER campaigns_audit_truncate AFTER TRUNCATE ON campaigns FOR EACH STATEMENT EXECUTE FUNCTION audit_config_change();

-- 2. A running experiment is frozen. Users are bucketed by hash, with no stored assignment, so changing the variant
--    weights or the traffic share mid-test silently moves users between arms, and the analysis cannot detect it
--    (Phase 6 open issue). Allowed: DRAFT -> RUNNING -> STOPPED, and renaming. A stopped experiment is never
--    restarted: its exposures belong to the old configuration; create a new experiment instead.
CREATE FUNCTION experiments_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status = 'RUNNING' AND (NEW.variants IS DISTINCT FROM OLD.variants
                                   OR NEW.traffic_pct IS DISTINCT FROM OLD.traffic_pct
                                   OR NEW.experiment_id IS DISTINCT FROM OLD.experiment_id) THEN
        RAISE EXCEPTION 'experiment % is RUNNING: its variants and traffic cannot change (users would move between arms); stop it and create a new experiment', OLD.experiment_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status = 'STOPPED' AND NEW.status <> 'STOPPED' THEN
        RAISE EXCEPTION 'experiment % is STOPPED and cannot run again; create a new experiment', OLD.experiment_id
            USING ERRCODE = 'check_violation';
    END IF;
    IF OLD.status = 'RUNNING' AND NEW.status = 'DRAFT' THEN
        RAISE EXCEPTION 'experiment % is RUNNING: it can only be STOPPED', OLD.experiment_id USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER experiments_guard BEFORE UPDATE ON experiments FOR EACH ROW EXECUTE FUNCTION experiments_guard();
