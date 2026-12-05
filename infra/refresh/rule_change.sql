-- Initiative 3a, Phase 6: a SYNTHETIC "rule change" that makes the next refresh rewrite many rows. For the usr- users
-- with (user number mod 100) < :percent, the stored tier is swapped (NONE<->GOLD, BRONZE<->SILVER: the same version,
-- other content, so the write rule must change the row back). Only rows whose version EQUALS the order history's are
-- swapped: a row an event made newer than the history is never touched by the refresh, so swapping it would leave it
-- wrong for good. Then (and with action=check alone) the number of usr- rows that differ from the history.
-- Usage: psql -v action=change -v percent=100 -f rule_change.sql   (about 4.9 million rows at 100)
--        psql -v action=check -v percent=0 -f rule_change.sql      (after a cycle: rows still different)
\set ON_ERROR_STOP on
\pset footer off
\timing on
SELECT :'action' = 'change' AS change \gset
\if :change
UPDATE entitlements e
   SET repeat_tier = CASE e.repeat_tier WHEN 'NONE' THEN 'GOLD' WHEN 'GOLD' THEN 'NONE'
                                        WHEN 'BRONZE' THEN 'SILVER' ELSE 'BRONZE' END
  FROM (SELECT user_id, max(state_version) AS version FROM refresh.order_history GROUP BY user_id) h
 WHERE h.user_id = e.user_id AND e.version = h.version
   AND e.user_id LIKE 'usr-%' AND substr(e.user_id, 5)::int % 100 < :percent;
\endif
WITH implied AS (
    SELECT user_id,
           count(*) FILTER (WHERE status IN ('PLACED', 'REFUNDED')) AS countable,
           max(state_version) AS version
    FROM refresh.order_history GROUP BY user_id)
SELECT count(*) AS users_with_history,
       count(*) FILTER (WHERE e.user_id IS NULL OR e.version < i.version
                           OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM
                               (i.countable = 0, CASE WHEN i.countable = 0 THEN 'NONE' WHEN i.countable < 3 THEN 'BRONZE'
                                                      WHEN i.countable < 10 THEN 'SILVER' ELSE 'GOLD' END)))
           AS differs_from_history,
       count(*) FILTER (WHERE e.version > i.version) AS stored_newer_than_history
FROM implied i LEFT JOIN entitlements e USING (user_id)
WHERE i.user_id LIKE 'usr-%';
