-- Initiative 3a, Phase 8: the cheap verification of a WRITE cycle at scale (runbook). verify_cycle.sql recomputes EVERY
-- user from the order history (about 12 s for 5 million users here, a job of its own at 100 million); this checks
--   the cycle is DONE and its shards are all DONE and tile its slice   (refresh.shards: one row per shard, cheap)
--   in a random SAMPLE of whole shards (each with probability 1 / :sample), no row differs from its history and no
--   row newer than its history carries the cycle's stamp. Whole shards, so the sample is read by key-range scans of
--   the primary keys: about 1/:sample of the data, not a scan of everything (hashing user_id would read it all)
-- Usage: psql -v cycle=N -v sample=100 -f verify_sample.sql      (about 1% of the shards, different ones each run)
-- A sampled PASS bounds the error rate, it does not prove zero: with 50,000 users sampled and none wrong, the share of
-- wrong rows is below 6 in 100,000 with 95% confidence (the "rule of three": 3 / sample size), for errors spread over
-- users. A whole shard left unprocessed is caught by checks 2-3, not by the sample.
\set ON_ERROR_STOP on
\pset footer off
WITH cycle AS (SELECT status, mode, from_key, to_key FROM refresh.cycles WHERE cycle_id = :cycle),
s AS (
    SELECT shard_no, start_key, end_key, state,
           lag(end_key) OVER (ORDER BY start_key NULLS FIRST) AS prev_end,
           row_number() OVER (ORDER BY start_key NULLS FIRST) AS i,
           count(*) OVER () AS n
    FROM refresh.shards WHERE cycle_id = :cycle),
tiling AS (
    SELECT count(*) FILTER (WHERE state <> 'DONE') AS not_done,
           count(*) FILTER (WHERE (i = 1 AND start_key IS DISTINCT FROM (SELECT from_key FROM cycle))
                               OR (i > 1 AND start_key IS DISTINCT FROM prev_end)
                               OR (i = n AND end_key IS DISTINCT FROM (SELECT to_key FROM cycle))
                               OR (i < n AND end_key IS NULL)) AS seams_wrong
    FROM s),
-- Closed bounds for the index: '' sorts before every key; the highest key plus a letter sorts after every key. (A join
-- on "start_key IS NULL OR user_id >= start_key" cannot use the index: measured 21.7 s, slower than the full check.)
picked AS MATERIALIZED (
    SELECT coalesce(start_key, '') AS lo,
           coalesce(end_key, (SELECT max(user_id) FROM refresh.order_history) || 'z') AS hi
    FROM refresh.shards WHERE cycle_id = :cycle AND random() < 1.0 / :sample),
implied AS (
    SELECT o.user_id,
           count(*) FILTER (WHERE o.status IN ('PLACED', 'REFUNDED')) AS countable,
           max(o.state_version) AS version
    FROM picked p CROSS JOIN LATERAL (
        SELECT user_id, status, state_version FROM refresh.order_history
        WHERE user_id >= p.lo AND user_id < p.hi) o
    GROUP BY o.user_id),
outcome AS (
    SELECT count(*) AS sampled,
           count(*) FILTER (WHERE e.user_id IS NULL OR e.version < i.version
                               OR (e.version = i.version AND (e.first_order_eligible, e.repeat_tier) IS DISTINCT FROM
                                   (i.countable = 0, CASE WHEN i.countable = 0 THEN 'NONE' WHEN i.countable < 3 THEN 'BRONZE'
                                                          WHEN i.countable < 10 THEN 'SILVER' ELSE 'GOLD' END)))
               AS differs,
           count(*) FILTER (WHERE e.version > i.version AND e.refresh_cycle_id = :cycle) AS newer_stamped
    FROM implied i LEFT JOIN entitlements e USING (user_id)),
checks(no, name, actual, wanted) AS (
    SELECT 1, 'cycle status and mode', (SELECT status || ' ' || mode FROM cycle), 'DONE WRITE'
    UNION ALL SELECT 2, 'gaps: shards not DONE', (SELECT not_done FROM tiling)::text, '0'
    UNION ALL SELECT 3, 'gaps: shard seams wrong', (SELECT seams_wrong FROM tiling)::text, '0'
    UNION ALL SELECT 4, 'sample: rows differing from history', (SELECT differs FROM outcome)::text, '0'
    UNION ALL SELECT 5, 'sample: newer rows stamped', (SELECT newer_stamped FROM outcome)::text, '0'),
r AS (SELECT no, name, actual, wanted, actual IS NOT DISTINCT FROM wanted AS ok FROM checks)
SELECT line FROM (
    SELECT no, 'CHECK ' || rpad(name, 36) || ' ' || rpad(coalesce(actual, 'NULL'), 10) || ' wanted ' || rpad(wanted, 10)
               || CASE WHEN ok THEN ' PASS' ELSE ' FAIL' END AS line FROM r
    UNION ALL
    SELECT 99, 'VERDICT cycle ' || :cycle || ' (sample: ' || (SELECT count(*) FROM picked) || ' shards, '
               || (SELECT sampled FROM outcome) || ' users): '
               || CASE WHEN bool_and(ok) AND (SELECT sampled FROM outcome) > 0 THEN 'PASS'
                       WHEN bool_and(ok) THEN 'NO SAMPLE (run again)' ELSE 'FAIL' END FROM r) x
ORDER BY no;
