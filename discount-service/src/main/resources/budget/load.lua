-- Loads a campaign into Redis exactly once per generation.
-- KEYS[1] = campaign hash; KEYS[2] = generation counter budget:{c}:gen (bumped by invalidate, never deleted);
-- KEYS[3..n] = user spend keys (same hash tag, so one cluster slot)
-- ARGV[1] = remaining cents, ARGV[2] = cap cents, ARGV[3] = generation the loader observed BEFORE reading PostgreSQL,
-- ARGV[4..] = spent cents for KEYS[3..]
-- Returns 1 loaded | 0 already loaded (a concurrent loader won) | -5 stale (an invalidate happened after our read)
if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
local gen = tonumber(redis.call('GET', KEYS[2]) or '0')
if gen ~= tonumber(ARGV[3]) then return -5 end
for i = 3, #KEYS do redis.call('SET', KEYS[i], ARGV[i + 1]) end
redis.call('HSET', KEYS[1], 'remaining', ARGV[1], 'cap', ARGV[2], 'epoch', gen)
return 1
