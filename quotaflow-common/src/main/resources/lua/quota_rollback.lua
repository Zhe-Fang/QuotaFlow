-- Atomic idempotent rollback (called on upstream failure OR RabbitMQ delay timeout)
-- KEYS[1] = qf:balance:{tenantId}
-- KEYS[2] = qf:reserve:{requestId}
-- KEYS[3] = (optional) qf:reserve:active:{tenantId}
-- ARGV[1] = (optional) requestId
-- ARGV[2] = (optional) targetStatus (default: 'ROLLED_BACK')
-- Return: {statusCode, balance}
--   1  = rolled back and refunded frozen quota
--   0  = already settled or rolled back (idempotent no-op)
--  -2  = balance key missing/evicted (caller must hydrate from MySQL before retrying)

if redis.call('EXISTS', KEYS[1]) == 0 then
    return {-2, 0}
end

local status = redis.call('HGET', KEYS[2], 'status')
if status ~= 'RESERVED' then
    local current = tonumber(redis.call('GET', KEYS[1]) or '0')
    return {0, current}
end

local targetStatus = ARGV[2] or 'ROLLED_BACK'
local reserved = tonumber(redis.call('HGET', KEYS[2], 'reserved') or '0')
local newBalance = redis.call('INCRBY', KEYS[1], reserved)
redis.call('HSET', KEYS[2], 'status', targetStatus)
redis.call('EXPIRE', KEYS[2], 3600)
if KEYS[3] and ARGV[1] then
    redis.call('SREM', KEYS[3], ARGV[1])
end
return {1, newBalance}
