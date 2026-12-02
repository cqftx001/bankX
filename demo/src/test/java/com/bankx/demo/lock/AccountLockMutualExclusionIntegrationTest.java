package com.bankx.demo.lock;

import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.lock.AccountLockExecutor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real Redis + Redisson: the lock must actually serialize work on one account,
 * and an opposite-direction transfer pair must not deadlock.
 * 中文：真实 Redis 验证互斥性，以及双向转账不会死锁。
 */
@SpringBootTest(properties = "bankx.lock.wait-ms=10000")
@ActiveProfiles("test")
@DisplayName("Account lock with real Redis")
class AccountLockMutualExclusionIntegrationTest {

    @Autowired private AccountLockExecutor executor;

    @Test
    @DisplayName("20 threads on one account: never more than one inside the critical section")
    void sameAccount_isMutuallyExclusive() throws Exception {
        UUID account = UUID.randomUUID();
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();

        runConcurrently(20, () -> executor.executeWithAccountLocks(List.of(account), () -> {
            int now = inside.incrementAndGet();
            maxInside.accumulateAndGet(now, Math::max);
            sleep(5);
            inside.decrementAndGet();
            return null;
        }));

        assertThat(maxInside.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("different accounts do not block each other")
    void differentAccounts_runInParallel() throws Exception {
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger maxInside = new AtomicInteger();

        runConcurrently(10, () -> executor.executeWithAccountLocks(List.of(UUID.randomUUID()), () -> {
            int now = inside.incrementAndGet();
            maxInside.accumulateAndGet(now, Math::max);
            sleep(100);
            inside.decrementAndGet();
            return null;
        }));

        assertThat(maxInside.get()).isGreaterThan(1);
    }

    @Test
    @DisplayName("A->B and B->A at the same time finish without deadlock")
    void oppositeTransfers_noDeadlock() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        AtomicInteger done = new AtomicInteger();

        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> executor.executeWithAccountLocks(List.of(a, b), () -> { sleep(5); return done.incrementAndGet(); }));
            tasks.add(() -> executor.executeWithAccountLocks(List.of(b, a), () -> { sleep(5); return done.incrementAndGet(); }));
        }
        runAll(tasks);

        assertThat(done.get()).isEqualTo(20);
    }

    @Test
    @DisplayName("a caller that cannot get the lock within wait-ms gets ACCOUNT_BUSY")
    void waitTimeout_accountBusy() throws Exception {
        UUID account = UUID.randomUUID();
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> holder = pool.submit(() -> executor.executeWithAccountLocks(List.of(account), () -> {
            holding.countDown();
            await(release);
            return null;
        }));
        holding.await();

        AccountLockExecutor impatient = new AccountLockExecutor(
                (org.redisson.api.RedissonClient) org.springframework.test.util.ReflectionTestUtils.getField(executor, "redissonClient"));
        org.springframework.test.util.ReflectionTestUtils.setField(impatient, "waitMs", 200L);

        assertThatThrownBy(() -> impatient.executeWithAccountLocks(List.of(account), () -> null))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACCOUNT_BUSY);

        release.countDown();
        holder.get(5, TimeUnit.SECONDS);
        pool.shutdown();
    }

    // ─── helpers ────────────────────────────────────────────

    private void runConcurrently(int threads, Runnable task) throws Exception {
        List<Runnable> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) tasks.add(task);
        runAll(tasks);
    }

    private void runAll(List<Runnable> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (Runnable t : tasks) {
            futures.add(pool.submit(() -> { await(start); t.run(); }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
