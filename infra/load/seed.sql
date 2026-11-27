-- SYNTHETIC load-test population (Phase 8). Not real users, not a migration: test data only.
-- The tables come from the app's Flyway migrations, so on a fresh database volume run `infra/load/run.sh` once first
-- (it builds the image and starts the app to migrate when the schema is missing), or this fails with
-- `relation "entitlements" does not exist`. Then:
--   docker compose -f infra/docker-compose.yml exec -T postgres psql -U discount -d discount -v n=1000000 -f - < infra/load/seed.sql
-- Users are 'lt-1' .. 'lt-<n>'; k6 draws rank k with Zipf probability and asks for 'lt-<k>'.
-- The mix (my choice, synthetic) is decided by a hash of the ID, so it is unrelated to the Zipf rank:
--   40% new (NO row, like a real user before the first order event; answered as first-order eligible)
--    5% cancelled-only (row, first-order eligible, tier NONE)
--   30% BRONZE (1-2 orders) · 17% SILVER (3-9) · 8% GOLD (10+)
-- That split is per USER. Per REQUEST (Zipf s = 1.0 over 1,000,000 users) the hot ranks dominate: new 33.91%,
-- cancelled-only 9.62%, BRONZE 32.95%, SILVER 17.45%, GOLD 6.07% (rank 1 is BRONZE, ranks 2-3 cancelled-only;
-- query in HANDBOOK, Phase 8). Explain results with the server's own entitlement.cache counts, not these shares.
-- Re-running replaces the population (the rows are deleted first), so every run starts from the same data.
\set ON_ERROR_STOP on
BEGIN;
DELETE FROM entitlements WHERE user_id LIKE 'lt-%';

WITH u AS (
    -- bigint modulo, not abs(): abs(-2^31) overflows int4 (the same trap as Math.abs in Phase 6)
    SELECT 'lt-' || g AS user_id, ((hashtext('lt-' || g)::bigint % 100) + 100) % 100 AS b
    FROM generate_series(1, :n) g
), c AS (
    SELECT user_id, b,
           CASE WHEN b < 40 THEN NULL         -- new: no row
                WHEN b < 45 THEN 0            -- cancelled-only
                WHEN b < 75 THEN 1 + b % 2    -- BRONZE
                WHEN b < 92 THEN 3 + b % 7    -- SILVER
                ELSE 10 + b % 20              -- GOLD
           END AS countable
    FROM u
)
INSERT INTO entitlements (user_id, first_order_eligible, repeat_tier, version, updated_at)
SELECT user_id,
       countable = 0,
       CASE WHEN countable = 0 THEN 'NONE' WHEN countable < 3 THEN 'BRONZE'
            WHEN countable < 10 THEN 'SILVER' ELSE 'GOLD' END,
       countable + 1,                         -- real versions start at 1; 0 means "never seen"
       now()
FROM c
WHERE countable IS NOT NULL;
COMMIT;

ANALYZE entitlements;
SELECT repeat_tier, first_order_eligible, count(*) FROM entitlements WHERE user_id LIKE 'lt-%'
GROUP BY 1, 2 ORDER BY 1, 2;
