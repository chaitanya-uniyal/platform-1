-- Profile of the SYNTHETIC order history (Initiative 3a, Phase 1): how much work one refresh cycle is, how unevenly it
-- is spread over users and over key ranges, and whether the history reproduces today's entitlements.
-- Read-only. Run against the local stack after `refresh-pipeline seed-orders`:
--   docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount -f - \
--     < refresh-pipeline/sql/order-history-profile.sql
\set ON_ERROR_STOP on
\pset footer off
\timing off

\echo '== 1. Size: rows, users, storage'
SELECT count(*) AS order_rows, count(DISTINCT user_id) AS users,
       round(count(*)::numeric / count(DISTINCT user_id), 2) AS orders_per_user
FROM refresh.order_history;
SELECT pg_size_pretty(pg_relation_size('refresh.order_history'))        AS heap,
       pg_size_pretty(pg_indexes_size('refresh.order_history'))         AS indexes,
       pg_size_pretty(pg_total_relation_size('refresh.order_history'))  AS total,
       round(pg_total_relation_size('refresh.order_history')::numeric
             / (SELECT reltuples FROM pg_class WHERE oid = 'refresh.order_history'::regclass)::numeric, 1)
                                                                        AS total_bytes_per_row;

\echo '== 2. Orders per user (the work of one user in a refresh is reading these rows)'
CREATE TEMP TABLE per_user AS
SELECT user_id, count(*) AS orders, count(*) FILTER (WHERE status IN ('PLACED', 'REFUNDED')) AS countable,
       max(state_version) AS version
FROM refresh.order_history GROUP BY user_id;
SELECT percentile_disc(0.5)   WITHIN GROUP (ORDER BY orders) AS p50,
       percentile_disc(0.9)   WITHIN GROUP (ORDER BY orders) AS p90,
       percentile_disc(0.99)  WITHIN GROUP (ORDER BY orders) AS p99,
       percentile_disc(0.999) WITHIN GROUP (ORDER BY orders) AS p999,
       max(orders) AS max
FROM per_user;
SELECT status, count(*) AS rows, round(100.0 * count(*) / sum(count(*)) OVER (), 2) AS pct
FROM refresh.order_history GROUP BY status ORDER BY status;

\echo '== 3. Concentration: share of all order rows held by the users with the most orders'
WITH ranked AS (
    SELECT orders, row_number() OVER (ORDER BY orders DESC) AS r, count(*) OVER () AS n, sum(orders) OVER () AS total
    FROM per_user)
SELECT top_pct AS top_pct_of_users, round(100.0 * sum(orders) / max(total), 2) AS pct_of_order_rows
FROM ranked, (VALUES (0.001), (0.01), (0.1), (1.0), (10.0), (50.0)) AS t(top_pct)
WHERE r <= n * top_pct / 100.0
GROUP BY top_pct ORDER BY top_pct;

\echo '== 4. The five heaviest users'
SELECT user_id, orders, round(100.0 * orders / (SELECT sum(orders) FROM per_user), 2) AS pct_of_all_rows
FROM per_user ORDER BY orders DESC LIMIT 5;

\echo '== 5. Equal user counts are not equal work: users split by user_id into N ranges of equal user count'
\echo '   (rows per range: the smallest, the median, the largest, and largest / median)'
WITH ranges AS (
    SELECT n, ntile(n) OVER (PARTITION BY n ORDER BY user_id) AS range_no, orders
    FROM per_user, (VALUES (16), (100), (1000)) AS t(n)),
per_range AS (SELECT n, range_no, sum(orders) AS rows FROM ranges GROUP BY n, range_no)
SELECT n AS ranges, min(rows) AS min_rows, percentile_disc(0.5) WITHIN GROUP (ORDER BY rows) AS median_rows,
       max(rows) AS max_rows,
       round(max(rows)::numeric / percentile_disc(0.5) WITHIN GROUP (ORDER BY rows), 2) AS max_over_median
FROM per_range GROUP BY n ORDER BY n;

\echo '== 6. Does the history reproduce entitlements? (history-implied eligibility, tier, version vs the stored row)'
\echo '   Tier thresholds as RepeatTiers (migration-core): NONE 0, BRONZE 1-2, SILVER 3-9, GOLD 10+.'
WITH implied AS (
    SELECT user_id, countable = 0 AS eligible,
           CASE WHEN countable = 0 THEN 'NONE' WHEN countable < 3 THEN 'BRONZE' WHEN countable < 10 THEN 'SILVER'
                ELSE 'GOLD' END AS tier,
           version
    FROM per_user)
SELECT CASE
           WHEN e.user_id IS NULL THEN 'no entitlement row'
           WHEN e.version > i.version THEN 'stored row is NEWER than the history'
           WHEN e.version < i.version THEN 'stored row is OLDER than the history'
           WHEN (e.first_order_eligible, e.repeat_tier) = (i.eligible, i.tier) THEN 'equal'
           ELSE 'same version, different content'
       END AS comparison,
       count(*) AS users
FROM implied i LEFT JOIN entitlements e USING (user_id)
GROUP BY 1 ORDER BY 2 DESC;
\echo '   Entitlement rows with no order history (not usr- users: other seeds and drill rows):'
SELECT split_part(user_id, '-', 1) AS prefix, count(*) AS rows
FROM entitlements e WHERE NOT EXISTS (SELECT 1 FROM per_user p WHERE p.user_id = e.user_id)
GROUP BY 1 ORDER BY 2 DESC;
