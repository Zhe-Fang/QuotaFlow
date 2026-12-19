-- Atomic settlement (refund excess or deduct overrun based on real LLM usage)
-- KEYS[1] = qf:balance:{tenantId}
-- KEYS[2] = qf:reserve:{requestId}
-- ARGV[1] = actualCost (non-negative integer microUSD)
-- Return: {statusCode, balance}
--   1  = settled successfully
--  -1  = reservation missing or already finalized (idempotent guard)

local status = redis.call('HGET', KEYS[2], 'status')
if status ~= 'RESERVED' then
    local current = tonumber(redis.call('GET', KEYS[1]) or '0')
    return {-1, current}
end

local reserved = tonumber(redis.call('HGET', KEYS[2], 'reserved') or '0')
local actual = tonumber(ARGV[1])
local delta = reserved - actual

local newBalance = redis.call('INCRBY', KEYS[1], delta)
redis.call('HSET', KEYS[2], 'status', 'SETTLED', 'actual', actual)
redis.call('EXPIRE', KEYS[2], 3600)
return {1, newBalance}
