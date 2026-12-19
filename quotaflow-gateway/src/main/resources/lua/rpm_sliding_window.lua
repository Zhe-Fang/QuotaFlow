-- Sliding-window RPM rate limiter using Redis ZSET (atomic inside Redis)
-- KEYS[1] = qf:rpm:{apiKeyId}
-- ARGV[1] = nowMs
-- ARGV[2] = windowMs (60000)
-- ARGV[3] = rpmLimit
-- ARGV[4] = uniqueMember (requestId)
-- Return: {allowed (1 or 0), remaining}

local nowMs = tonumber(ARGV[1])
local windowMs = tonumber(ARGV[2])
local limit = tonumber(ARGV[3])
local windowStart = nowMs - windowMs

redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, windowStart)
local currentCount = redis.call('ZCARD', KEYS[1])

if currentCount >= limit then
    return {0, 0}
end

redis.call('ZADD', KEYS[1], nowMs, ARGV[4])
redis.call('PEXPIRE', KEYS[1], windowMs + 5000)
return {1, limit - currentCount - 1}
