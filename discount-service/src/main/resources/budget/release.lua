-- Compensation: give back a reserved spend that could not be recorded durably.
-- KEYS[1] = campaign hash, KEYS[2] = user spend key, KEYS[3] = in-flight set, KEYS[4] = in-flight details;
-- ARGV[1] = amount cents, ARGV[2] = epoch returned by reserve, ARGV[3] = reservation ID ('' if unknown).
-- The reservation will never commit, so it stops being in flight whatever the epoch. The budget is credited only if
-- the campaign is still in the same epoch: after an invalidate + reload the state was rebuilt (and subtracted the
-- reservation as in flight), so crediting it there would need to know that; it is left as a safe under-spend.
-- Returns 1 released | 0 credit ignored (not loaded or different epoch)
if ARGV[3] ~= '' then
  redis.call('ZREM', KEYS[3], ARGV[3])
  redis.call('HDEL', KEYS[4], ARGV[3])
end
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
if tonumber(redis.call('HGET', KEYS[1], 'epoch')) ~= tonumber(ARGV[2]) then return 0 end
redis.call('HINCRBY', KEYS[1], 'remaining', tonumber(ARGV[1]))
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
redis.call('SET', KEYS[2], math.max(0, spent - tonumber(ARGV[1])))
return 1
