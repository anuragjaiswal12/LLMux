-- Atomic budget reservation for one virtual key.
--
-- KEYS[1]  budget:{keyId}         hash: limit, spent, reserved, and r:<id> = amount per open reservation
-- KEYS[2]  budget:{keyId}:expiry  sorted set: member = reservation id, score = expiry (epoch ms)
-- ARGV[1]  budget limit from PostgreSQL (micro-USD), used only on first load
-- ARGV[2]  spent from PostgreSQL (micro-USD), used only on first load
-- ARGV[3]  reservation id
-- ARGV[4]  cost to reserve (micro-USD)
-- ARGV[5]  reservation TTL in milliseconds
--
-- Returns {allowed, remaining}
--   allowed: 1 = reserved, 0 = not enough budget
--   remaining: limit - spent - reserved after this call

local budget = KEYS[1]
local expiry = KEYS[2]
local id = ARGV[3]
local cost = tonumber(ARGV[4])

-- 1. First use since Redis started. HSETNX never overwrites, so Redis's spend wins over the database's.
redis.call('HSETNX', budget, 'limit', ARGV[1])
redis.call('HSETNX', budget, 'spent', ARGV[2])
redis.call('HSETNX', budget, 'reserved', 0)

-- 2. Release expired reservations. Redis's clock, so every gateway instance agrees on "now".
local time = redis.call('TIME')          -- {seconds, microseconds}
local seconds = tonumber(time[1])
local micros = tonumber(time[2])
local nowMs = seconds * 1000 + math.floor(micros / 1000)

local expired = redis.call('ZRANGEBYSCORE', expiry, '-inf', nowMs)

for _, expiredId in ipairs(expired) do
    local amount = tonumber(redis.call('HGET', budget, 'r:' .. expiredId) or 0)
    redis.call('HINCRBY', budget, 'reserved', -amount)
    redis.call('HDEL', budget, 'r:' .. expiredId)
end
redis.call('ZREMRANGEBYSCORE', expiry, '-inf', nowMs)

-- 3. Check
local limit = tonumber(redis.call('HGET', budget, 'limit'))
local spent = tonumber(redis.call('HGET', budget, 'spent'))
local reserved = tonumber(redis.call('HGET', budget, 'reserved'))

if spent + reserved + cost > limit then
    return {0, limit - spent -reserved}
end

-- 4. Reserve
redis.call('HSET', budget, 'r:' .. id, cost)
redis.call('HINCRBY', budget, 'reserved', cost)
redis.call('ZADD', expiry, nowMs + tonumber(ARGV[5]), id)

return {1, limit - spent - reserved - cost}