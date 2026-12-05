-- Initiative 3a, Phase 8: the rollout of the new pipeline (the plan: "first runs in dry-run mode ... compared with the
-- old job's. Then it runs for real on a small slice of users, then on all of them").
--
-- mode: decided when the cycle is planned, never per process, so two processes on one cycle can never disagree about
-- whether to write. A DRY_RUN cycle computes every user and compares with the stored row (the write rule) but writes
-- no entitlement; its leases, checkpoints and per-shard counts work exactly as in a WRITE cycle.
--
-- from_key / to_key: the slice of the key space the cycle covers, [from_key, to_key); NULL = unbounded (the whole key
-- space, as before). The shards tile exactly the slice: the first starts at from_key, the last ends at to_key.
--
-- changed_rows: per shard, the rows the cycle changed (WRITE: rows sent) or would change (DRY_RUN), added by the lease
-- renewal in each batch's own transaction, like the checkpoint: exact under takeovers.
ALTER TABLE refresh.cycles
    ADD COLUMN mode     text NOT NULL DEFAULT 'WRITE' CHECK (mode IN ('WRITE', 'DRY_RUN')),
    ADD COLUMN from_key text,
    ADD COLUMN to_key   text,
    ADD CHECK (from_key IS NULL OR to_key IS NULL OR from_key < to_key);

-- Was: the first shard and only it starts below every key. A slice's first shard starts at from_key, so: only the
-- first shard may start below every key (a NULL start anywhere else would overlap the shards before it).
ALTER TABLE refresh.shards
    DROP CONSTRAINT shards_check1,
    ADD CONSTRAINT shards_null_start_only_first CHECK (start_key IS NOT NULL OR shard_no = 1),
    ADD COLUMN changed_rows bigint CHECK (changed_rows >= 0);
