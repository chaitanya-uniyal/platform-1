-- Open-issue sweep after Initiative 3a (row 17): V14 guards TRUNCATE of entitlements, but a DELETE (with or without a
-- WHERE) could still empty or thin the old store while PostgreSQL is written and may serve reads. A STATEMENT-level
-- trigger runs once per statement, not per row, so it costs nothing on 5.6 million rows (the reason V14 left it out
-- was a row trigger).
--   OLD_ONLY:  allowed (the table is the seed's and the operator's business before the migration).
--   DUAL_*:    refused, like TRUNCATE: rows deleted here would be missing from reads and from the parity comparison.
--   NEW_ONLY:  allowed; deleting PostgreSQL's copy goes through decommission-delete, whose guards compare the table
--              with its snapshot (count and content), so a DELETE beforehand is caught there.
CREATE FUNCTION entitlements_delete_guard() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    strategy text;
BEGIN
    SELECT setting_value INTO strategy FROM migration_settings WHERE setting_key = 'entitlement-write-strategy' FOR SHARE;
    IF strategy LIKE 'DUAL\_%' THEN
        RAISE EXCEPTION 'rows of entitlements cannot be deleted under %: PostgreSQL is still written and may serve reads', strategy
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END
$$;
CREATE TRIGGER entitlements_delete_guard BEFORE DELETE ON entitlements
    FOR EACH STATEMENT EXECUTE FUNCTION entitlements_delete_guard();
