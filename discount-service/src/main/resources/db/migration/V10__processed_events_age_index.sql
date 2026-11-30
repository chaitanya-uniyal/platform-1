-- Open-issue sweep: processed_events is purged by age (ProcessedEventsJanitor), oldest first, in small batches. This
-- index makes each batch an index range scan instead of a scan of the whole table. CONCURRENTLY: the consumer keeps
-- inserting while it is built (Flyway runs it outside a transaction; its transactional lock is off, see V9).
CREATE INDEX CONCURRENTLY IF NOT EXISTS processed_events_processed_at_idx ON processed_events (processed_at);
