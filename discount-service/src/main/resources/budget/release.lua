-- Compensation: give back a reserved spend that could not be recorded durably.
-- KEYS[1] = campaign hash, KEYS[2] = user spend key; ARGV[1] = amount cents, ARGV[2] = epoch returned by reserve.
-- Only honoured if the campaign is still in the same epoch: after an invalidate + reload the state was rebuilt from
-- durable redemptions, which never contained this reservation, so crediting it would invent budget.
-- Returns 1 released | 0 ignored (not loaded or different epoch)
if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
if tonumber(redis.call('HGET', KEYS[1], 'epoch')) ~= tonumber(ARGV[2]) then return 0 end
redis.call('HINCRBY', KEYS[1], 'remaining', tonumber(ARGV[1]))
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
redis.call('SET', KEYS[2], math.max(0, spent - tonumber(ARGV[1])))
return 1
