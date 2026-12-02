package com.bankx.demo.common.ratelimit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Atomic sliding-window rate limiter backed by a Redis sorted set and a Lua script
 * (resources/scripts/sliding_window_rate_limit.lua).
 *
 * Every method returns 0 when the caller is allowed, otherwise the milliseconds to wait.
 *
 * Fail-open: if Redis is unreachable we allow the request and log a warning. A Redis outage
 * should not take down login or payments; money correctness is still enforced by the database.
 *
 * 中文：基于 ZSET + Lua 的原子滑动窗口限流。Redis 不可用时放行（fail-open）并告警。
 */
@Slf4j
@Component
public class SlidingWindowRateLimiter {

    private static final RedisScript<Long> SCRIPT = new DefaultRedisScript<>(
            loadScript(), Long.class);

    private final StringRedisTemplate redisTemplate;

    public SlidingWindowRateLimiter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /** Counts this call if under the limit. Returns 0 if allowed, else ms until retry. */
    public long tryAcquire(String key, int limit, long windowMs) {
        return run(key, limit, windowMs, "acquire");
    }

    /** Checks whether the key is blocked without counting anything. */
    public long peek(String key, int limit, long windowMs) {
        return run(key, limit, windowMs, "peek");
    }

    /** Always counts one hit (e.g. a failed login). Returns ms blocked after recording, or 0. */
    public long record(String key, int limit, long windowMs) {
        return run(key, limit, windowMs, "record");
    }

    public void reset(String key) {
        try {
            redisTemplate.delete(key);
        } catch (DataAccessException e) {
            log.warn("Rate limiter reset failed, key={}, cause={}", key, e.getMessage());
        }
    }

    private long run(String key, int limit, long windowMs, String mode) {
        try {
            Long result = redisTemplate.execute(SCRIPT, List.of(key),
                    String.valueOf(windowMs), String.valueOf(limit), mode, UUID.randomUUID().toString());
            return result == null ? 0 : result;
        } catch (DataAccessException e) {
            log.warn("Rate limiter unavailable, failing open. key={}, cause={}", key, e.getMessage());
            return 0;
        }
    }

    private static String loadScript() {
        try (var in = new ClassPathResource("scripts/sliding_window_rate_limit.lua").getInputStream()) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot load rate limit Lua script", e);
        }
    }
}
