-- Atomic check-and-spend (Option B). Redis runs a script without interleaving other commands, so the
-- checks and the decrements below cannot be split by a concurrent request.
-- KEYS[1] = campaign hash budget:{c}   (fields: remaining, cap; integer cents)
-- KEYS[2] = user spend  budget:{c}:u:<userId>   (integer cents; absent = 0 once the campaign is loaded)
-- ARGV[1] = amount in cents
-- Returns: 1 spent | -1 campaign not loaded | -2 user cap exceeded | -3 insufficient budget
if redis.call('EXISTS', KEYS[1]) == 0 then return -1 end
local remaining = tonumber(redis.call('HGET', KEYS[1], 'remaining'))
local cap = tonumber(redis.call('HGET', KEYS[1], 'cap'))
local amount = tonumber(ARGV[1])
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
if spent + amount > cap then return -2 end
if remaining < amount then return -3 end
redis.call('HINCRBY', KEYS[1], 'remaining', -amount)
redis.call('INCRBY', KEYS[2], amount)
return 1
