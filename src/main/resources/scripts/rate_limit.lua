-- Atomic rate-limit check for one virtual key.
-- Redis runs the whole script as one command: nothing else can run between the read and the write.
--
-- KEYS[1]  rl:{keyId}   hash with the fields "requests" and "tokens"
-- ARGV[1]  RPM limit
-- ARGV[2]  TPM limit
-- ARGV[3]  estimated tokens for this request
-- ARGV[4]  window length in seconds
--
-- Returns 0 = allowed, 1 = over the RPM limit, 2 = over the TPM limit

local key = KEYS[1]
-- HGET returns false for a missing field; treat that as 0

local requests = tonumber(redis.call('HGET', key, 'requests') or 0)
local tokens = tonumber(redis.call('HGET', key, 'tokens') or 0)

if requests + 1 > tonumber(ARGV[1]) then
    return 1
end

if tokens + tonumber(ARGV[3]) > tonumber(ARGV[2]) then
    return 2
end

redis.call('HINCRBY', key, 'requests', 1)
redis.call('HINCRBY', key, 'tokens', ARGV[3])

-- NX: set the expiry only if the key has none, so the window starts at its first request
redis.call('EXPIRE', key, ARGV[4], 'NX')

return 0