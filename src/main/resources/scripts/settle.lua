-- Settles one reservation after the provider call.
--
-- KEYS[1]  budget:{keyId}
-- KEYS[2]  budget:{keyId}:expiry
-- KEYS[3]  rl:{keyId}       the rate-limit counters from rate_limit.lua
-- ARGV[1]  reservation id
-- ARGV[2]  actual cost (micro-USD), 0 when the call failed
-- ARGV[3]  token correction: real tokens - estimated tokens (usually negative)
--
-- Returns {stillHeld, remaining}
--   stillHeld: 1 if the reservation was still open, 0 if reserve.lua had already released it as expired
--   remaining: limit - spent - reserved after this settle (other requests' holds count as used)

local budget = KEYS[1]
local expiry = KEYS[2]
local rateLimit = KEYS[3]
local id = ARGV[1]
local actualCost = tonumber(ARGV[2])
local tokenCorrection = tonumber(ARGV[3])

-- 1. Remove the hold, if it's still there. If it expired, reserve.lua already took it out of
--    'reserved', and subtracting it again would make 'reserved' go negative.

local held = redis.call('HGET', budget, 'r:' .. id)
if held then
    redis.call('HINCRBY', budget, 'reserved', -tonumber(held))
    redis.call('HDEL', budget, 'r:' .. id)
    redis.call('ZREM', expiry, id)
end

-- 2. Charge the real cost, even if the hold expired: the provider was paid either way
if actualCost > 0 then
    redis.call('HINCRBY', budget, 'spent', actualCost)
end

-- 3. Correct the TPM counter. Only if the window still exists: HINCRBY on a missing key
--    would create a counter with no expiry. Never let it go below 0.
if tokenCorrection ~= 0 and redis.call('EXISTS', rateLimit) == 1 then
    local tokens = redis.call('HINCRBY', rateLimit, 'tokens', tokenCorrection)
    if tokens < 0 then
        redis.call('HSET', rateLimit, 'tokens', 0)
    end
end

-- 4. What's left, for the x-llmux-budget-remaining header.
--    'or 0': if Redis lost the hash mid-call, HGET returns false, and arithmetic on nil would fail
local limit = tonumber(redis.call('HGET', budget, 'limit') or 0)
local spent = tonumber(redis.call('HGET', budget, 'spent') or 0)
local reserved = tonumber(redis.call('HGET', budget, 'reserved') or 0)
local remaining = limit - spent - reserved

if held then
    return {1, remaining}
end
return {0, remaining}