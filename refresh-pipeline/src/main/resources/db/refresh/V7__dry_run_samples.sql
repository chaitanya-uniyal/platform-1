-- Open-issue sweep after Initiative 3a (row 57): a dry run's counts show THAT rows differ, not WHICH or how. A DRY_RUN
-- cycle now keeps a sample: the first user of each batch that would change (about one in a thousand users when many
-- change), with the stored row (NULL columns: no row yet) and the computed one, written in the batch's own transaction
-- like its checkpoint. A person reads these before letting the real cycle write.
CREATE TABLE refresh.dry_run_samples (
    cycle_id          bigint  NOT NULL REFERENCES refresh.cycles ON DELETE CASCADE,
    user_id           text    NOT NULL,
    stored_eligible   boolean,
    stored_tier       text,
    stored_version    bigint,
    computed_eligible boolean NOT NULL,
    computed_tier     text    NOT NULL,
    computed_version  bigint  NOT NULL,
    PRIMARY KEY (cycle_id, user_id)
);
