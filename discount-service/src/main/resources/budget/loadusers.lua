-- One batch of a large campaign's user spend keys, written BEFORE the campaign hash exists (no spend can run then).
-- KEYS[1] = campaign hash, KEYS[2] = generation counter, KEYS[3..] = user spend keys
-- ARGV[1] = generation the loader observed before reading PostgreSQL, ARGV[2..] = spent cents for KEYS[3..]
-- Returns 1 written | 0 already loaded (another loader won) | -5 stale (an invalidate happened after our read)
if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
if tonumber(redis.call('GET', KEYS[2]) or '0') ~= tonumber(ARGV[1]) then return -5 end
for i = 3, #KEYS do redis.call('SET', KEYS[i], ARGV[i - 1]) end
return 1
