package com.bankx.demo.ratelimit;

import com.bankx.demo.common.ratelimit.SlidingWindowRateLimiter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the Lua sliding-window script against a real Redis.
 * 中文：用真实 Redis 验证 Lua 滑动窗口脚本的三种模式和原子性。
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Sliding-window rate limiter (Redis + Lua)")
class SlidingWindowRateLimiterIntegrationTest {

    @Autowired private SlidingWindowRateLimiter limiter;
    @Autowired private StringRedisTemplate redisTemplate;

    private String newKey() {
        return "test:ratelimit:" + UUID.randomUUID();
    }

    @Test
    @DisplayName("acquire allows up to the limit, then blocks with a wait no longer than the window")
    void acquire_blocksAfterLimit() {
        String key = newKey();
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.tryAcquire(key, 3, 60_000)).isZero();
        }
        long wait = limiter.tryAcquire(key, 3, 60_000);
        assertThat(wait).isPositive().isLessThanOrEqualTo(60_000);
        // A rejected call must not be counted
        assertThat(redisTemplate.opsForZSet().zCard(key)).isEqualTo(3);
        assertThat(redisTemplate.getExpire(key)).isPositive();
    }

    @Test
    @DisplayName("the window slides: old hits expire and free up slots")
    void window_slides() throws InterruptedException {
        String key = newKey();
        assertThat(limiter.tryAcquire(key, 2, 300)).isZero();
        assertThat(limiter.tryAcquire(key, 2, 300)).isZero();
        assertThat(limiter.tryAcquire(key, 2, 300)).isPositive();

        Thread.sleep(400);

        assertThat(limiter.tryAcquire(key, 2, 300)).isZero();
    }

    @Test
    @DisplayName("peek never counts; record always counts")
    void peek_and_record() {
        String key = newKey();
        for (int i = 0; i < 5; i++) {
            assertThat(limiter.peek(key, 2, 60_000)).isZero();
        }
        assertThat(redisTemplate.hasKey(key)).isFalse();

        assertThat(limiter.record(key, 2, 60_000)).isZero();      // 1 hit
        assertThat(limiter.record(key, 2, 60_000)).isPositive();  // 2 hits = limit, now blocked
        assertThat(limiter.peek(key, 2, 60_000)).isPositive();

        limiter.reset(key);
        assertThat(limiter.peek(key, 2, 60_000)).isZero();
    }

    @Test
    @DisplayName("50 concurrent callers against limit 10: exactly 10 pass (script is atomic)")
    void concurrentAcquire_isAtomic() throws Exception {
        String key = newKey();
        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Long>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Callable<Long> call = () -> {
                start.await();
                return limiter.tryAcquire(key, 10, 60_000);
            };
            results.add(pool.submit(call));
        }
        start.countDown();

        int allowed = 0;
        for (Future<Long> f : results) {
            if (f.get() == 0) allowed++;
        }
        pool.shutdown();

        assertThat(allowed).isEqualTo(10);
        assertThat(redisTemplate.opsForZSet().zCard(key)).isEqualTo(10);
    }
}
