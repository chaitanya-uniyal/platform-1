-- Compensation: give back a reserved spend that could not be recorded durably.
-- KEYS[1] = campaign hash, KEYS[2] = user spend key, ARGV[1] = amount cents. Returns 1, or 0 if not loaded.
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
redis.call('HINCRBY', KEYS[1], 'remaining', tonumber(ARGV[1]))
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
redis.call('SET', KEYS[2], math.max(0, spent - tonumber(ARGV[1])))
return 1
