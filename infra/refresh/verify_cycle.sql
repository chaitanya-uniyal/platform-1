-- Initiative 3a, Phase 7: did a cycle leave NO GAPS and NO DUPLICATES? One line per check, PASS or FAIL.
-- Phase 8: a cycle may cover a SLICE [from_key, to_key) of the key space (refresh.cycles), and may be a DRY_RUN.
-- Usage: psql -v cycle=N -v expected=E -v written=W -v newer=K -f verify_cycle.sql
--   expected = rows that differed from the history before the cycle (rule_change.sql's differs_from_history)
--   written  = COMMITTED row writes of entitlements during the cycle (failure_run.sh AUDIT=1: a trigger counts them).
--              pg_stat_user_tables' n_tup_ins + n_tup_upd also count rows of transactions that rolled back (a batch
--              in flight when its JVM was killed), so they are exact only when nothing rolled back (I3a Phase 7)
--   newer    = rows newer than the history before the cycle (an order event was applied after the history's copy)
--   (all three counted within the cycle's slice; for the whole key space as in Phase 7)
-- No gaps:       the shards tile the key space (first starts at -inf, each starts where the previous ended, the last
--                ends at +inf), every shard is DONE, and afterwards no user's row differs from its history.
-- No duplicates: the cycle stamped exactly `expected` rows and exactly `expected` row writes committed: a row written
--                twice would make `written` larger.
-- Events kept:   the rows newer than the history are still newer, and the cycle stamped none of them.
-- Counted:       the shards' changed_rows (added in each committed batch) equal `expected` ('n/a' for a cycle run
--                before refresh V6, which kept no count).
-- DRY_RUN:       nothing written (0 stamped, 0 committed writes) and the `expected` rows still differ: the dry run
--                counted exactly the rows a real cycle would change.
\set ON_ERROR_STOP on
\pset footer off
WITH cycle AS (SELECT status, mode = 'DRY_RUN' AS dry, from_key, to_key FROM refresh.cycles WHERE cycle_id = :cycle),
s AS (
    SELECT shard_no, start_key, end_key, state,
           lag(end_key) OVER (ORDER BY start_key NULLS FIRST) AS prev_end,
           row_number() OVER (ORDER BY start_key NULLS FIRST) AS i,
           count(*) OVER () AS n
    FROM refresh.shards WHERE cycle_id = :cycle),
tiling AS (
    SELECT count(*) AS shards,
           count(*) FILTER (WHERE state <> 'DONE') AS not_done,
           count(*) FILTER (WHERE (i = 1 AND start_key IS DISTINCT FROM (SELECT from_key FROM cycle))
                               OR (i > 1 AND start_key IS DISTINCT FROM prev_end)
                               OR (i = n AND end_key IS DISTINCT FROM (SELECT to_key FROM cycle))
                               OR (i < n AND end_key IS NULL)) AS seams_wrong,
           (SELECT sum(changed_rows) FROM refresh.shards WHERE cycle_id = :cycle) AS counted
    FROM s),
implied AS (
    SELECT o.user_id,
           count(*) FILTER (WHERE o.status IN ('PLACED', 'REFUNDED')) AS countable,
           max(o.state_version) AS version
    FROM refresh.order_history o, cycle
    WHERE (cycle.from_key IS NULL OR o.user_id >= cycle.from_key) AND (cycle.to_key IS NULL OR o.user_id < cycle.to_key)
    GROUP BY o.user_id),
outcome AS (
    SELECT count(*) FILTER (WHERE e.user_id IS NULL OR e.version < i.version
                               OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM
                                   (i.countable = 0, CASE WHEN i.countable = 0 THEN 'NONE' WHEN i.countable < 3 THEN 'BRONZE'
                                                          WHEN i.countable < 10 THEN 'SILVER' ELSE 'GOLD' END)))
               AS differs,
           count(*) FILTER (WHERE e.version > i.version) AS newer,
           count(*) FILTER (WHERE e.version > i.version AND e.refresh_cycle_id = :cycle) AS newer_stamped
    FROM implied i LEFT JOIN entitlements e USING (user_id)),
stamped AS (SELECT count(*) AS n FROM entitlements WHERE refresh_cycle_id = :cycle),
checks(no, name, actual, wanted) AS (
    SELECT 1, 'cycle status',                        (SELECT status FROM cycle),            'DONE'
    UNION ALL SELECT 2, 'gaps: shards not DONE',     (SELECT not_done FROM tiling)::text,   '0'
    UNION ALL SELECT 3, 'gaps: shard seams wrong',   (SELECT seams_wrong FROM tiling)::text, '0'
    UNION ALL SELECT 4, 'gaps: rows differing from history', (SELECT differs FROM outcome)::text,
                     CASE WHEN (SELECT dry FROM cycle) THEN :'expected' ELSE '0' END
    UNION ALL SELECT 5, 'dups: rows stamped with the cycle', (SELECT n FROM stamped)::text,
                     CASE WHEN (SELECT dry FROM cycle) THEN '0' ELSE :'expected' END
    UNION ALL SELECT 6, 'dups: committed row writes',:'written',
                     CASE WHEN (SELECT dry FROM cycle) THEN '0' ELSE :'expected' END
    UNION ALL SELECT 7, 'events: rows newer than history', (SELECT newer FROM outcome)::text, :'newer'
    UNION ALL SELECT 8, 'events: newer rows stamped', (SELECT newer_stamped FROM outcome)::text, '0'
    -- NULL for every shard = a cycle run before refresh V6 (no count kept): reported, not judged.
    UNION ALL SELECT 9, 'count: shards'' changed_rows', coalesce((SELECT counted FROM tiling)::text, 'n/a'),
                     CASE WHEN (SELECT counted FROM tiling) IS NULL THEN 'n/a' ELSE :'expected' END),
r AS (SELECT no, name, actual, wanted, actual IS NOT DISTINCT FROM wanted AS ok FROM checks)
SELECT line FROM (
    SELECT no, 'CHECK ' || rpad(name, 36) || ' ' || rpad(coalesce(actual, 'NULL'), 10) || ' wanted ' || rpad(wanted, 10)
               || CASE WHEN ok THEN ' PASS' ELSE ' FAIL' END AS line FROM r
    UNION ALL
    SELECT 99, 'VERDICT cycle ' || :cycle
               || CASE WHEN (SELECT dry FROM cycle) THEN ' (DRY_RUN)' ELSE '' END
               || CASE WHEN (SELECT from_key IS NOT NULL OR to_key IS NOT NULL FROM cycle)
                       THEN ' slice [' || coalesce((SELECT from_key FROM cycle), '-inf') || ', '
                            || coalesce((SELECT to_key FROM cycle), '+inf') || ')' ELSE '' END || ': '
               || CASE WHEN bool_and(ok) THEN 'PASS (no gaps, no duplicates)' ELSE 'FAIL' END FROM r) x
ORDER BY no;
