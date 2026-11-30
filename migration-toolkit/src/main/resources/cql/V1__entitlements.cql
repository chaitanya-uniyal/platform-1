-- Entitlements in ScyllaDB (Initiative 2, Phase 2). Query-first design: the table exists to answer exactly the two
-- queries discount-service makes (docs/data/i2-phase-1-workload-profile-2026-11-30.txt, section 10):
--   1. SELECT ... WHERE user_id = ?          (point read on every page view, behind the Redis cache)
--   2. upsert by user_id, only if newer      (order events through Kafka)
--
-- Partition key = user_id, no clustering column: one partition holds exactly one row of about 64 bytes, so no
-- partition can grow without bound. The partitioner hashes user_id to a token, so the 1% of users with half of all
-- writes are spread over the whole ring; a single hot user is still a hot partition (one key, one replica set),
-- which the cache in front absorbs for reads.
--
-- "Only if newer" is NOT a condition in this table: every write sets its cell timestamp to the entitlement version
-- (INSERT ... USING TIMESTAMP <version>). Cassandra-style stores keep, per cell, the value with the highest write
-- timestamp, so the highest version wins whatever order the writes arrive in, with no read-before-write and no
-- lightweight transaction. version is also stored as a column so it can be read and compared (parity checker).
-- Rule for every writer of this table: ALWAYS write with USING TIMESTAMP = version (see ScyllaEntitlementStore).
--
-- Compaction: Leveled. Reads vastly outnumber writes, and hot users are overwritten many times; with size-tiered
-- compaction (the default) the versions of one row can sit in many SSTables that a read must merge. Leveled keeps a
-- row in about one SSTable per level, at the cost of more compaction writes, which this read-heavy table can afford.
CREATE TABLE IF NOT EXISTS ${keyspace}.entitlements (
    user_id              text PRIMARY KEY,
    first_order_eligible boolean,
    repeat_tier          text,
    version              bigint,
    updated_at           timestamp
) WITH compaction = {'class': 'LeveledCompactionStrategy'}
  AND comment = 'user -> discount entitlement; every write USING TIMESTAMP = version';
