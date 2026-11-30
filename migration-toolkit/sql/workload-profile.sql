-- Workload profile of the entitlement data (Initiative 2, Phase 1): "characterise the workload before choosing a store".
-- Read-only. Run against the local stack after `migration-toolkit seed`:
--   docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount -v n=5000000 -f - \
--     < migration-toolkit/sql/workload-profile.sql
-- :n is the seeded population size (seed.users). All data here is SYNTHETIC.
\set ON_ERROR_STOP on
\pset footer off
\timing off

\echo '== 1. Rows by key prefix (usr- = Initiative 2 seed, lt- = Phase 8 load-test seed)'
SELECT split_part(user_id, '-', 1) AS prefix, count(*) AS entitlements FROM entitlements GROUP BY 1 ORDER BY 2 DESC;
SELECT split_part(user_id, '-', 1) AS prefix, count(*) AS known_users FROM known_users GROUP BY 1 ORDER BY 2 DESC;

\echo '== 2. Storage: heap, indexes, total (whole tables, all prefixes)'
SELECT relname,
       pg_size_pretty(pg_relation_size(oid))        AS heap,
       pg_size_pretty(pg_indexes_size(oid))         AS indexes,
       pg_size_pretty(pg_total_relation_size(oid))  AS total,
       round(pg_total_relation_size(oid)::numeric / greatest(reltuples, 1)::numeric, 1) AS total_bytes_per_row
FROM pg_class WHERE relname IN ('entitlements', 'known_users') ORDER BY relname;

\echo '== 3. Value size of one entitlement (usr- rows): the whole row as stored, and per column'
SELECT round(avg(pg_column_size(e.*)), 1)                 AS avg_row_bytes,
       round(avg(pg_column_size(user_id)), 1)              AS user_id,
       round(avg(pg_column_size(first_order_eligible)), 1) AS eligible,
       round(avg(pg_column_size(repeat_tier)), 1)          AS tier,
       round(avg(pg_column_size(version)), 1)              AS version,
       round(avg(pg_column_size(updated_at)), 1)           AS updated_at
FROM entitlements e WHERE user_id LIKE 'usr-%';

\echo '== 4. Entitlement state (usr- rows): tier and first-order eligibility'
SELECT repeat_tier, first_order_eligible, count(*) AS users,
       round(100.0 * count(*) / sum(count(*)) OVER (), 2) AS pct_users
FROM entitlements WHERE user_id LIKE 'usr-%' GROUP BY 1, 2 ORDER BY 1, 2;

\echo '== 5. Write skew: version = order state changes so far = writes this row has received'
SELECT percentile_disc(0.5)   WITHIN GROUP (ORDER BY version) AS p50,
       percentile_disc(0.9)   WITHIN GROUP (ORDER BY version) AS p90,
       percentile_disc(0.99)  WITHIN GROUP (ORDER BY version) AS p99,
       percentile_disc(0.999) WITHIN GROUP (ORDER BY version) AS p999,
       max(version) AS max, sum(version) AS total_writes
FROM entitlements WHERE user_id LIKE 'usr-%';

WITH ranked AS (
    SELECT version, row_number() OVER (ORDER BY version DESC) AS r, count(*) OVER () AS n, sum(version) OVER () AS total
    FROM entitlements WHERE user_id LIKE 'usr-%'
)
SELECT top_pct_of_users,
       round(100.0 * sum(version) / min(total), 2) AS pct_of_all_writes
FROM ranked, (VALUES (0.1), (1), (10), (20), (50)) AS t(top_pct_of_users)
WHERE r <= n * top_pct_of_users / 100
GROUP BY top_pct_of_users ORDER BY top_pct_of_users;

\echo '== 6. Read skew of the MODEL (Zipf s = 1.0 over :n users; the share of reads the top users get). Computed, not measured traffic'
WITH w AS (SELECT k, 1.0 / k AS weight FROM generate_series(1, :n) k),
     h AS (SELECT sum(weight) AS total FROM w)
SELECT top_pct_of_users,
       round(100.0 * (SELECT sum(weight) FROM w WHERE k <= :n * top_pct_of_users / 100) / h.total, 2) AS pct_of_all_reads
FROM h, (VALUES (0.1), (1), (10), (20), (50)) AS t(top_pct_of_users) ORDER BY top_pct_of_users;

\echo '== 7. Recency: share of usr- rows last written within each window before as-of (max updated_at)'
WITH a AS (SELECT max(updated_at) AS as_of FROM entitlements WHERE user_id LIKE 'usr-%')
SELECT window_days,
       round(100.0 * count(*) FILTER (WHERE e.updated_at > a.as_of - make_interval(days => window_days)) / count(*), 2) AS pct_rows
FROM entitlements e, a, (VALUES (1), (7), (30), (365), (730)) AS t(window_days)
WHERE e.user_id LIKE 'usr-%' GROUP BY window_days ORDER BY window_days;

\echo '== 8. Hot rows are scattered: the heap pages holding the 1% most-written usr- rows, against the pages holding any usr- row'
WITH hot AS (
    SELECT (ctid::text::point)[0] AS page FROM entitlements WHERE user_id LIKE 'usr-%' ORDER BY version DESC LIMIT (:n / 100)
), per_page AS (SELECT page, count(*) AS c FROM hot GROUP BY page)
SELECT (SELECT count(*) FROM per_page)  AS pages_with_hot_rows,
       (SELECT count(DISTINCT (ctid::text::point)[0]) FROM entitlements WHERE user_id LIKE 'usr-%') AS pages_with_usr_rows,
       (SELECT max(c) FROM per_page)    AS max_hot_rows_on_one_page,
       (SELECT count(*) FROM hot)       AS hot_rows;

\echo '== 9. The hottest five users (most writes)'
SELECT user_id, version, repeat_tier, updated_at FROM entitlements WHERE user_id LIKE 'usr-%' ORDER BY version DESC LIMIT 5;
