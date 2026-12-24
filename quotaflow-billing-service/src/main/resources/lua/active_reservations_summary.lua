-- Atomically summarizes active RESERVED reservations for a tenant and prunes stale set members in 1 RTT.
-- KEYS[1]: qf:reserve:active:{tenantId}
-- ARGV[1]: qf:reserve: prefix
-- Returns: { activeCount, totalReservedMicroUsd }
local activeKey = KEYS[1]
local reservePrefix = ARGV[1]

local members = redis.call('SMEMBERS', activeKey)
local activeCount = 0
local totalReserved = 0

for _, reqId in ipairs(members) do
    local rKey = reservePrefix .. reqId
    local status = redis.call('HGET', rKey, 'status')
    if status == 'RESERVED' then
        activeCount = activeCount + 1
        local amt = tonumber(redis.call('HGET', rKey, 'reserved'))
        if amt then
            totalReserved = totalReserved + amt
        end
    else
        redis.call('SREM', activeKey, reqId)
    end
end

return { activeCount, totalReserved }
