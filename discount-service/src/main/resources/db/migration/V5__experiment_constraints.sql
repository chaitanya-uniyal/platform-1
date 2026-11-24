-- Phase 6. At most one RUNNING experiment at a time: two experiments changing prices for the same users would
-- interact, and neither result could be read on its own. Production systems run many experiments in mutually
-- exclusive "layers"; this platform enforces the simple version in the database, where no code path can bypass it.
CREATE UNIQUE INDEX experiments_one_running_idx ON experiments (status) WHERE status = 'RUNNING';

-- The analysis export reads one experiment's exposures; the primary key (user_id, experiment_id) cannot serve that.
CREATE INDEX exposure_log_experiment_idx ON exposure_log (experiment_id);
