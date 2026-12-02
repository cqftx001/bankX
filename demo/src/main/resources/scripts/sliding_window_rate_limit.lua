-- Sliding-window rate limiter on a sorted set. Runs atomically inside Redis.
-- 滑动窗口限流：ZSET 存每次请求的时间戳，整个脚本原子执行。
--
-- KEYS[1]  window key, e.g. ratelimit:money-movement:user:{id}
-- ARGV[1]  window length in ms
-- ARGV[2]  limit (max hits inside the window)
-- ARGV[3]  mode:
--            acquire  add a hit only if under the limit (normal API throttling)
--            peek     never add, only report (check before login)
--            record   always add (count a failed login)
-- ARGV[4]  unique member for this hit
--
-- Returns 0 when allowed / not blocked, otherwise the milliseconds until a slot frees up.

-- Use Redis server time, so app servers with skewed clocks share one timeline.
local t = redis.call('TIME')
local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local window = tonumber(ARGV[1])
local limit = tonumber(ARGV[2])
local mode = ARGV[3]

-- 1. Drop hits that have slid out of the window.
redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now - window)
local count = redis.call('ZCARD', KEYS[1])

-- 2. Record this hit when the mode allows it.
if mode == 'record' or (mode == 'acquire' and count < limit) then
    redis.call('ZADD', KEYS[1], now, ARGV[4])
    redis.call('PEXPIRE', KEYS[1], window)
    if mode == 'acquire' then
        return 0
    end
    count = count + 1
end

if count < limit then
    return 0
end

-- 3. Blocked: the (count - limit)-th oldest hit has to expire before a slot frees up.
local entry = redis.call('ZRANGE', KEYS[1], count - limit, count - limit, 'WITHSCORES')
local wait = tonumber(entry[2]) + window - now
if wait < 1 then
    wait = 1
end
return wait
