-- Atomic check-and-spend (Option B). Redis runs a script without interleaving other commands, so the
-- checks and the decrements below cannot be split by a concurrent request.
-- KEYS[1] = campaign hash budget:{c}  (fields: remaining, cap in integer cents; epoch = load generation)
-- KEYS[2] = user spend  budget:{c}:u:<userId>  (integer cents; absent = 0 once the campaign is loaded)
-- ARGV[1] = amount in cents
-- Returns {code, epoch}: code 1 spent | -1 not loaded | -2 user cap exceeded | -3 insufficient budget.
-- The epoch is the reservation's fencing token: release() is only honoured for the same epoch (see release.lua).
if redis.call('EXISTS', KEYS[1]) == 0 then return {-1, 0} end
local h = redis.call('HMGET', KEYS[1], 'remaining', 'cap', 'epoch')
local remaining, cap, epoch = tonumber(h[1]), tonumber(h[2]), tonumber(h[3])
local amount = tonumber(ARGV[1])
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
if spent + amount > cap then return {-2, epoch} end
if remaining < amount then return {-3, epoch} end
redis.call('HINCRBY', KEYS[1], 'remaining', -amount)
redis.call('INCRBY', KEYS[2], amount)
return {1, epoch}
