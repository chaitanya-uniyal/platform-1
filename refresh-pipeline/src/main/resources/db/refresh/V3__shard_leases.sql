-- Initiative 3a, Phase 3: workers claim shards with time-limited leases held in the database.
-- Every time below is the DATABASE's clock (clock_timestamp()), never a worker's: one clock, so worker clock skew
-- cannot make a lease look valid to one worker and expired to another.
ALTER TABLE refresh.shards
    ADD COLUMN lease_owner      text,                      -- worker id (host:pid:thread) holding or last holding it
    ADD COLUMN lease_epoch      bigint  NOT NULL DEFAULT 0 CHECK (lease_epoch >= 0),  -- +1 per claim: the fencing token
    ADD COLUMN lease_expires_at timestamptz,               -- NULL = not leased
    ADD COLUMN attempts         integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),     -- claims so far
    ADD COLUMN completed_at     timestamptz,
    ADD COLUMN completed_by     text,
    ADD CHECK (lease_expires_at IS NULL OR lease_owner IS NOT NULL),
    ADD CHECK ((completed_at IS NULL) = (completed_by IS NULL)),
    ADD CHECK (completed_at IS NULL OR lease_expires_at IS NULL);   -- a completed shard holds no lease

ALTER TABLE refresh.cycles
    DROP CONSTRAINT cycles_status_check,
    ADD CHECK (status IN ('PLANNED', 'RUNNING', 'DONE')),
    ADD COLUMN started_at  timestamptz,
    ADD COLUMN finished_at timestamptz;
