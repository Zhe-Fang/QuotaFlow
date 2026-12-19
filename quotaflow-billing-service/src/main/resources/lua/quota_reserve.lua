-- Atomic quota reservation (runs inside Redis single thread, zero concurrent overdraw)
-- KEYS[1] = qf:balance:{tenantId}
-- KEYS[2] = qf:reserve:{requestId}
-- KEYS[3] = (optional) qf:reserve:active:{tenantId}
-- ARGV[1] = reserveAmount (positive integer microUSD)
-- ARGV[2] = reserveTtlSeconds
-- ARGV[3] = tenantId
-- ARGV[4] = (optional) requestId
-- Return: {statusCode, balance}
--   1  = reserved successfully
--  -1  = insufficient balance
--  -2  = balance key missing (needs hydration from MySQL)
--  -3  = duplicate reservation for requestId

local balanceRaw = redis.call('GET', KEYS[1])
if not balanceRaw then
    return {-2, 0}
end

if redis.call('EXISTS', KEYS[2]) == 1 then
    return {-3, tonumber(balanceRaw)}
end

local balance = tonumber(balanceRaw)
local reserve = tonumber(ARGV[1])
if balance < reserve then
    return {-1, balance}
end

local ttl = tonumber(ARGV[2])
local newBalance = redis.call('DECRBY', KEYS[1], reserve)
redis.call('HSET', KEYS[2], 'tenantId', ARGV[3], 'reserved', reserve, 'status', 'RESERVED')
redis.call('EXPIRE', KEYS[2], ttl)
if KEYS[3] and ARGV[4] then
    redis.call('SADD', KEYS[3], ARGV[4])
    redis.call('EXPIRE', KEYS[3], ttl)
end
return {1, newBalance}
