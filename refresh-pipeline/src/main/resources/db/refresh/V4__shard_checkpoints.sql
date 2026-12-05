-- Initiative 3a, Phase 4: refresh.shards becomes the checkpoint table. One row per shard of a cycle records its state,
-- the last user it has written, and a heartbeat. The checkpoint (last_key, heartbeat_at) is written by the SAME
-- statement that renews the lease at the start of every write batch, so it commits or rolls back together with that
-- batch's entitlement writes: the checkpoint never claims work that did not commit.
ALTER TABLE refresh.shards
    ADD COLUMN state        text    NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'RUNNING', 'DONE', 'FAILED')),
    ADD COLUMN last_key     text,                          -- the last user written; a resume starts after it
    ADD COLUMN heartbeat_at timestamptz,                   -- the last progress (a committed batch) by its owner
    ADD COLUMN failures     integer NOT NULL DEFAULT 0 CHECK (failures >= 0),   -- attempts that ended in an error
    ADD COLUMN last_error   text,
    ADD COLUMN failed_at    timestamptz;

-- Existing rows (cycles run before V4): their state from the lease columns.
UPDATE refresh.shards SET state = CASE
    WHEN completed_at IS NOT NULL THEN 'DONE'
    WHEN lease_owner IS NOT NULL THEN 'RUNNING'
    ELSE 'PENDING' END;

ALTER TABLE refresh.shards
    ADD CHECK ((state = 'DONE') = (completed_at IS NOT NULL)),
    ADD CHECK ((state = 'FAILED') = (failed_at IS NOT NULL)),
    ADD CHECK (state NOT IN ('DONE', 'FAILED') OR lease_expires_at IS NULL),   -- finished shards hold no lease
    ADD CHECK (state <> 'RUNNING' OR lease_expires_at IS NOT NULL),           -- running = leased (maybe expired: a dead owner)
    ADD CHECK (last_key IS NULL OR start_key IS NULL OR last_key >= start_key),
    ADD CHECK (last_key IS NULL OR end_key IS NULL OR last_key < end_key);
