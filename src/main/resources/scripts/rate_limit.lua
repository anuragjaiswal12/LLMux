-- Atomic rate-limit check for one virtual key.
-- Redis runs the whole script as one command: nothing else can run between the read and the write.
--
-- KEYS[1]  rl:{keyId}   hash with the fields "requests" and "tokens"
-- ARGV[1]  RPM limit
-- ARGV[2]  TPM limit
-- ARGV[3]  estimated tokens for this request
-- ARGV[4]  window length in seconds
--
-- Returns {outcome, requests, tokens, ttl}
--   outcome: 0 = allowed, 1 = over the RPM limit, 2 = over the TPM limit
--   requests, tokens: the counters after this request (unchanged if it was rejected)
--   ttl: seconds until the window resets

local key = KEYS[1]

-- HGET returns false for a missing field; treat that as 0
local requests = tonumber(redis.call('HGET', key, 'requests') or 0)
local tokens = tonumber(redis.call('HGET', key, 'tokens') or 0)

local outcome = 0
if requests + 1 > tonumber(ARGV[1]) then
    outcome = 1
elseif tokens + tonumber(ARGV[3]) > tonumber(ARGV[2]) then
    outcome = 2
else
    requests = redis.call('HINCRBY', key, 'requests', 1)
    tokens = redis.call('HINCRBY', key, 'tokens', ARGV[3])
end

-- NX: set the expiry only if the key has none. Running it on every call (not only when allowed)
-- means a key that somehow lost its expiry can't stay blocked forever.
redis.call('EXPIRE', key, ARGV[4], 'NX')

return {outcome, requests, tokens, redis.call('TTL', key)}