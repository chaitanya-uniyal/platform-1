-- Initiative 3a, Phase 2: the measured cost model and the shard plan of a refresh cycle.

-- One row per calibration: time(range) = per_range_us + per_user_us * users + per_order_us * orders, fitted by least
-- squares over sample key ranges processed for real (read, recompute, write). The planner uses the latest row.
CREATE TABLE refresh.cost_models (
    model_id      bigint           GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    measured_at   timestamptz      NOT NULL DEFAULT now(),
    per_range_us  double precision NOT NULL,                          -- fixed cost of one range (queries, commits)
    per_user_us   double precision NOT NULL CHECK (per_user_us > 0),  -- mostly the entitlement write
    per_order_us  double precision NOT NULL CHECK (per_order_us > 0), -- reading and folding one order row
    r_squared     double precision NOT NULL CHECK (r_squared <= 1),
    sample_ranges integer          NOT NULL CHECK (sample_ranges >= 3),
    sample_users  bigint           NOT NULL CHECK (sample_users > 0),
    sample_orders bigint           NOT NULL CHECK (sample_orders > 0)
);

-- One row per refresh cycle. Phase 2 only plans (status PLANNED); later phases run it.
CREATE TABLE refresh.cycles (
    cycle_id      bigint           GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    planned_at    timestamptz      NOT NULL DEFAULT now(),
    strategy      text             NOT NULL CHECK (strategy IN ('COST', 'EQUAL_USERS')),
    -- COST: estimated microseconds per shard; EQUAL_USERS: users per shard.
    target        double precision NOT NULL CHECK (target > 0),
    cost_model_id bigint           NOT NULL REFERENCES refresh.cost_models,
    users         bigint           NOT NULL CHECK (users >= 0),
    orders        bigint           NOT NULL CHECK (orders >= 0),
    est_cost_us   double precision NOT NULL CHECK (est_cost_us >= 0),
    status        text             NOT NULL DEFAULT 'PLANNED' CHECK (status IN ('PLANNED'))
);

-- The shards of a cycle: contiguous ranges of user_id that together cover EVERY possible key (the first starts below
-- every key, the last ends above every key), so a user who appears after planning still belongs to exactly one shard.
-- Keys are compared by PostgreSQL only, in the column's collation: the same order as the primary-key indexes the
-- shards are scanned with. Contiguity (each end_key = the next start_key) is checked by the planner before insert.
CREATE TABLE refresh.shards (
    cycle_id        bigint           NOT NULL REFERENCES refresh.cycles ON DELETE CASCADE,
    shard_no        integer          NOT NULL CHECK (shard_no >= 1),
    start_key       text,                         -- inclusive; NULL = below every key (shard 1 only)
    end_key         text,                         -- exclusive; NULL = above every key (the last shard only)
    users           bigint           NOT NULL CHECK (users >= 0),
    orders          bigint           NOT NULL CHECK (orders >= 0),
    est_cost_us     double precision NOT NULL CHECK (est_cost_us >= 0),
    -- Filled by measure-plan (one process, shards in order): what the shard really cost.
    measured_ms     bigint,
    measured_users  bigint,
    measured_orders bigint,
    PRIMARY KEY (cycle_id, shard_no),
    UNIQUE (cycle_id, start_key),
    CHECK (start_key IS NULL OR end_key IS NULL OR start_key < end_key),
    CHECK ((start_key IS NULL) = (shard_no = 1))
);
