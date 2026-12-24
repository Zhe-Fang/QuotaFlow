-- Atomically records an upstream channel failure and trips the 3-state circuit breaker to OPEN
-- with exponential backoff cooldown, preventing TTL-less key leaks and double-escalation races.
-- KEYS[1]: qf:channel:cooldown:{channelId}
-- KEYS[2]: qf:channel:halfopen:{channelId}
-- KEYS[3]: qf:channel:fail:{channelId}
-- KEYS[4]: qf:channel:probe:{channelId}
-- KEYS[5]: qf:channel:opencount:{channelId}
-- ARGV[1]: failureThreshold
-- ARGV[2]: failureWindowSeconds
-- ARGV[3]: baseCooldownSeconds
-- ARGV[4]: maxCooldownSeconds
-- Returns: { tripped (0/1), failCount, consecutiveOpens, backoffCooldown }
local cooldownKey = KEYS[1]
local halfOpenKey = KEYS[2]
local failKey = KEYS[3]
local probeKey = KEYS[4]
local openCountKey = KEYS[5]

local threshold = tonumber(ARGV[1])
local windowSec = tonumber(ARGV[2])
local baseCooldown = tonumber(ARGV[3])
local maxCooldown = tonumber(ARGV[4])

local function tripOpen()
    local opens = redis.call('INCR', openCountKey)
    if opens == 1 then
        redis.call('EXPIRE', openCountKey, 600)
    end
    local shift = math.min(4, math.max(0, opens - 1))
    local backoff = math.min(maxCooldown, baseCooldown * (2 ^ shift))
    local halfOpenTtl = math.max(backoff * 4, 120)
    redis.call('SET', cooldownKey, '1', 'EX', backoff)
    redis.call('SET', halfOpenKey, '1', 'EX', halfOpenTtl)
    redis.call('DEL', failKey, probeKey)
    return { 1, 0, opens, backoff }
end

if redis.call('EXISTS', cooldownKey) == 1 then
    return { 0, 0, 0, 0 }
end

if redis.call('EXISTS', halfOpenKey) == 1 then
    return tripOpen()
end

local count = redis.call('INCR', failKey)
if count == 1 then
    redis.call('EXPIRE', failKey, windowSec)
end

if count >= threshold then
    local res = tripOpen()
    res[2] = count
    return res
end

return { 0, count, 0, 0 }
