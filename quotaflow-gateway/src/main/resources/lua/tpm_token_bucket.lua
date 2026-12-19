-- Atomic O(1) Redis Lua Token Bucket for Tokens-Per-Minute (TPM) rate limiting.
-- KEYS[1] = qf:tpm:{apiKeyId}
-- ARGV[1] = now_ms
-- ARGV[2] = capacity (tpmLimit, tokens per 60,000ms)
-- ARGV[3] = requested_tokens
-- ARGV[4] = mode ("CHECK" for gateway admission; "POST_DEDUCT" for billing actual completion token deduction)
-- Returns: { allowed (1 or 0), remaining_tokens_floor }

local key = KEYS[1]
local now_ms = tonumber(ARGV[1])
local capacity = tonumber(ARGV[2])
local requested = tonumber(ARGV[3])
local mode = ARGV[4] or 'CHECK'

if capacity <= 0 then
    return {1, 0}
end

local data = redis.call('HMGET', key, 'tokens', 'last_refill_ms')
local tokens = tonumber(data[1])
local last_refill_ms = tonumber(data[2])

if not tokens or not last_refill_ms then
    tokens = capacity
    last_refill_ms = now_ms
else
    local elapsed_ms = math.max(0, now_ms - last_refill_ms)
    local refill = (elapsed_ms * capacity) / 60000.0
    tokens = math.min(capacity, tokens + refill)
    last_refill_ms = now_ms
end

if mode == 'POST_DEDUCT' then
    -- Allow bounded negative debt (down to -capacity) so oversized outputs cannot bypass subsequent TPM checks
    tokens = math.max(-capacity, tokens - requested)
    redis.call('HSET', key, 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))
    redis.call('EXPIRE', key, 120)
    return {1, math.max(0, math.floor(tokens))}
end

if tokens >= requested then
    tokens = tokens - requested
    redis.call('HSET', key, 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))
    redis.call('EXPIRE', key, 120)
    return {1, math.floor(tokens)}
else
    -- Persist refilled timestamp without deducting so subsequent checks see accurate refill state
    redis.call('HSET', key, 'tokens', tostring(tokens), 'last_refill_ms', tostring(last_refill_ms))
    redis.call('EXPIRE', key, 120)
    return {0, math.max(0, math.floor(tokens))}
end
