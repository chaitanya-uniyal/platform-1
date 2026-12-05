-- Initiative 3a, Phase 5: at most ONE cycle runs at a time. Two cycles writing the same users at once could interleave
-- older and newer results; with one running cycle, a cycle's writes can only be overtaken by a LATER cycle, which the
-- write rule (refresh_cycle_id never goes backwards on changed content) then respects.
CREATE UNIQUE INDEX cycles_one_running ON refresh.cycles ((true)) WHERE status = 'RUNNING';
