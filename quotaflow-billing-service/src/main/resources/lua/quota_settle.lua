-- Atomic settlement (refund excess or deduct overrun based on real LLM usage)
-- KEYS[1] = qf:balance:{tenantId}
-- KEYS[2] = qf:reserve:{requestId}
-- KEYS[3] = (optional) qf:reserve:active:{tenantId}
-- ARGV[1] = actualCost (non-negative integer microUSD)
-- ARGV[2] = (optional) requestId
-- Return: {statusCode, balance}
--   1  = settled normally from RESERVED
--   2  = late compensatory deduction after ROLLED_BACK_TIMEOUT (prevents slow-request free-ride)
--  -1  = reservation missing or already finalized (idempotent guard)
--  -2  = balance key missing/evicted (caller must hydrate from MySQL before retrying)

if redis.call('EXISTS', KEYS[1]) == 0 then
    return {-2, 0}
end

local status = redis.call('HGET', KEYS[2], 'status')
local actual = tonumber(ARGV[1])

if status == 'RESERVED' then
    local reserved = tonumber(redis.call('HGET', KEYS[2], 'reserved') or '0')
    local delta = reserved - actual
    local newBalance = redis.call('INCRBY', KEYS[1], delta)
    redis.call('HSET', KEYS[2], 'status', 'SETTLED', 'actual', actual)
    redis.call('EXPIRE', KEYS[2], 3600)
    if KEYS[3] and ARGV[2] then
        redis.call('SREM', KEYS[3], ARGV[2])
    end
    return {1, newBalance}
end

if status == 'ROLLED_BACK_TIMEOUT' then
    -- Reservation was refunded by delay guard, but slow upstream request eventually succeeded:
    -- deduct actualCost directly so wallet & usage_ledger stay strictly balanced.
    local newBalance = redis.call('DECRBY', KEYS[1], actual)
    redis.call('HSET', KEYS[2], 'status', 'SETTLED_LATE', 'actual', actual)
    redis.call('EXPIRE', KEYS[2], 3600)
    if KEYS[3] and ARGV[2] then
        redis.call('SREM', KEYS[3], ARGV[2])
    end
    return {2, newBalance}
end

local current = tonumber(redis.call('GET', KEYS[1]) or '0')
return {-1, current}
