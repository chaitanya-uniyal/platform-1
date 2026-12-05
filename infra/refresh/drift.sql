-- Initiative 3a, Phase 5: SYNTHETIC drift for the refresh to repair, on three disjoint sets of usr- users
-- (user number mod 997 = 1, 2, 3), then the number of rows the write rule must change (computed from the history).
-- Usage: psql -v action=corrupt -f drift.sql   (corrupt, then print the expectation)
--        psql -v action=check   -f drift.sql   (after a cycle: rows still different from the history, by set)
\set ON_ERROR_STOP on
\pset footer off
SELECT :'action' = 'corrupt' AS corrupt \gset
\if :corrupt
UPDATE entitlements SET repeat_tier = CASE WHEN repeat_tier = 'GOLD' THEN 'NONE' ELSE 'GOLD' END
 WHERE user_id LIKE 'usr-%' AND substr(user_id, 5)::int % 997 = 1;           -- A: wrong content, same version
DELETE FROM entitlements WHERE user_id LIKE 'usr-%' AND substr(user_id, 5)::int % 997 = 2;   -- B: missing row
UPDATE entitlements SET version = version - 1
 WHERE user_id LIKE 'usr-%' AND substr(user_id, 5)::int % 997 = 3 AND version > 0;            -- C: one event behind
\endif
WITH affected AS (
    SELECT k.user_id, substr(k.user_id, 5)::int % 997 AS set_no
    FROM known_users k WHERE k.user_id LIKE 'usr-%' AND substr(k.user_id, 5)::int % 997 IN (1, 2, 3)),
implied AS (
    SELECT a.user_id, a.set_no, h.countable = 0 AS eligible,
           CASE WHEN h.countable = 0 THEN 'NONE' WHEN h.countable < 3 THEN 'BRONZE' WHEN h.countable < 10 THEN 'SILVER'
                ELSE 'GOLD' END AS tier,
           h.version
    FROM affected a
    CROSS JOIN LATERAL (SELECT count(*) FILTER (WHERE status IN ('PLACED', 'REFUNDED')) AS countable,
                               max(state_version) AS version
                        FROM refresh.order_history o WHERE o.user_id = a.user_id) h)
SELECT i.set_no,
       count(*) AS users,
       count(*) FILTER (WHERE e.user_id IS NULL OR e.version < i.version
                           OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM (i.eligible, i.tier)))
           AS differs_from_history,
       count(*) FILTER (WHERE e.version > i.version) AS stored_newer_than_history
FROM implied i LEFT JOIN entitlements e USING (user_id)
GROUP BY i.set_no ORDER BY i.set_no;
