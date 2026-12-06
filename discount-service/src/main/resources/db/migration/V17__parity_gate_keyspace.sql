-- Open-issue sweep after Initiative 3a (row 29): the parity gate (V12, V14) trusts the latest PASS in parity_scan_runs,
-- whatever keyspace that scan compared. A parity-scan run with the wrong --scylla.keyspace (a lab copy, another
-- environment's) could open the gate for a store nobody checked. The keyspace the service reads is now a setting,
-- and a PASS of any other keyspace cannot be recorded. A FAIL of any keyspace can: it never opens anything.
INSERT INTO migration_settings (setting_key, setting_value) VALUES ('parity-gate-keyspace', 'discount');

CREATE FUNCTION parity_scan_keyspace_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    gate text;
BEGIN
    IF NEW.verdict <> 'PASS' THEN
        RETURN NEW;
    END IF;
    SELECT setting_value INTO gate FROM migration_settings WHERE setting_key = 'parity-gate-keyspace';
    IF NEW.keyspace IS DISTINCT FROM gate THEN
        RAISE EXCEPTION 'a PASS of keyspace % cannot be recorded: the parity gate is for keyspace % (setting parity-gate-keyspace)',
            NEW.keyspace, gate USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END
$$;
CREATE TRIGGER parity_scan_keyspace_guard BEFORE INSERT OR UPDATE ON parity_scan_runs
    FOR EACH ROW EXECUTE FUNCTION parity_scan_keyspace_guard();
