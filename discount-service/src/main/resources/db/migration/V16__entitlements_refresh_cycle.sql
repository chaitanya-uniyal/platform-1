-- Initiative 3a, Phase 5: the refresh pipeline stamps each entitlement it CHANGES with its cycle_id.
-- NULL = never changed by a refresh. The event path (the Kafka consumer) does not touch this column: it says which
-- refresh cycle last changed the row, not who wrote it last. No foreign key: the cycles live in the pipeline's own
-- schema (refresh), which this service neither owns nor reads. Nullable without a default: a metadata-only change,
-- instant even on millions of rows.
ALTER TABLE entitlements ADD COLUMN refresh_cycle_id bigint CHECK (refresh_cycle_id >= 0);
