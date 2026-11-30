-- Atomic check-and-spend (Option B). Redis runs a script without interleaving other commands, so the
-- checks and the decrements below cannot be split by a concurrent request.
-- KEYS[1] = campaign hash budget:{c}  (fields: remaining, cap in integer cents; epoch = load generation)
-- KEYS[2] = user spend  budget:{c}:u:<userId>  (integer cents; absent = 0 once the campaign is loaded)
-- KEYS[3] = in-flight reservations budget:{c}:inflight (sorted set: reservation ID -> expiry, ms since the epoch)
-- KEYS[4] = in-flight details budget:{c}:inflight:d (hash: reservation ID -> "<userId>\n<cents>")
-- ARGV[1] = amount in cents, ARGV[2] = reservation ID (the idempotency key), ARGV[3] = in-flight TTL in ms
-- Returns {code, epoch}: code 1 spent | -1 not loaded | -2 user cap exceeded | -3 insufficient budget.
-- The epoch is the reservation's fencing token: release() is only honoured for the same epoch (see release.lua).
-- A spend is recorded as in flight until its transaction commits (a reload then finds it in PostgreSQL), it is
-- released, or the TTL passes: a reload in between subtracts it, so a reservation that commits after a reload is not
-- forgotten (that was an overspend window, I1 Phase 5 open issue).
if redis.call('EXISTS', KEYS[1]) == 0 then return {-1, 0} end
local h = redis.call('HMGET', KEYS[1], 'remaining', 'cap', 'epoch')
local remaining, cap, epoch = tonumber(h[1]), tonumber(h[2]), tonumber(h[3])
local amount = tonumber(ARGV[1])
local spent = tonumber(redis.call('GET', KEYS[2]) or '0')
if spent + amount > cap then return {-2, epoch} end
if remaining < amount then return {-3, epoch} end
redis.call('HINCRBY', KEYS[1], 'remaining', -amount)
redis.call('INCRBY', KEYS[2], amount)
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local user = string.sub(KEYS[2], string.len(KEYS[1]) + 4)   -- after "budget:{c}:u:"
redis.call('ZADD', KEYS[3], now + tonumber(ARGV[3]), ARGV[2])
redis.call('HSET', KEYS[4], ARGV[2], user .. '\n' .. ARGV[1])
return {1, epoch}
