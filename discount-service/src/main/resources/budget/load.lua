-- Loads a campaign into Redis exactly once: concurrent loaders race, the first one wins, the rest are no-ops.
-- KEYS[1] = campaign hash; KEYS[2..n] = user spend keys (same hash tag, so one cluster slot)
-- ARGV[1] = remaining cents, ARGV[2] = cap cents, ARGV[3..] = spent cents for KEYS[2..]
if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
for i = 2, #KEYS do redis.call('SET', KEYS[i], ARGV[i + 1]) end
redis.call('HSET', KEYS[1], 'remaining', ARGV[1], 'cap', ARGV[2])
return 1
