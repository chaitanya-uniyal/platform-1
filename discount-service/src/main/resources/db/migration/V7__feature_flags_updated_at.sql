-- Phase 7 review fix. updated_at was only set on INSERT, so an operator's UPDATE (the rollout step or the kill
-- switch) left no timestamp to line up with the latency and mismatch graphs. Set it on every UPDATE.
CREATE FUNCTION feature_flags_touch() RETURNS trigger AS $$
BEGIN
    NEW.updated_at := now();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER feature_flags_touch
    BEFORE UPDATE ON feature_flags
    FOR EACH ROW EXECUTE FUNCTION feature_flags_touch();
