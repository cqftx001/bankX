package com.bankx.demo.common.lock;

import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.exception.BaseException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Serializes balance-changing operations per account with a Redis distributed lock.
 *
 * Design rules (see REDIS_NOTES.md §2):
 *  1. The lock MUST wrap the database transaction: lock -> begin -> commit -> unlock.
 *     Unlocking before commit would let the next holder read a stale balance.
 *  2. Multiple accounts are locked in sorted order, so two opposite transfers cannot deadlock.
 *  3. No explicit leaseTime: Redisson's watchdog renews the lease while this JVM is alive,
 *     and stops renewing if the process dies, so the lock frees itself.
 *  4. This lock is an efficiency lock, not a correctness lock. JPA @Version on Account stays
 *     as the fencing token: if the lock is ever lost (GC pause, Redis failover), the stale
 *     writer's UPDATE ... WHERE version = ? matches 0 rows and rolls back.
 *  5. If Redis is unreachable we fail open and rely on @Version, instead of blocking all payments.
 *
 * 中文：账户级分布式锁。锁包在事务外；多账户排序加锁防死锁；watchdog 自动续期；
 * @Version 乐观锁作为 fencing token 兜底；Redis 不可用时放行，由数据库保证正确性。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AccountLockExecutor {

    static final String LOCK_PREFIX = "lock:account:";

    private final RedissonClient redissonClient;

    @Value("${bankx.lock.wait-ms:3000}")
    private long waitMs;

    public <T> T executeWithAccountLocks(Collection<UUID> accountIds, Supplier<T> action) {
        RLock[] locks = accountIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .map(id -> redissonClient.getLock(LOCK_PREFIX + id))
                .toArray(RLock[]::new);
        if (locks.length == 0) {
            return action.get();
        }
        RLock lock = locks.length == 1 ? locks[0] : redissonClient.getMultiLock(locks);

        boolean acquired;
        try {
            acquired = lock.tryLock(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BaseException(ErrorCode.ACCOUNT_BUSY, "Interrupted while waiting for account lock");
        } catch (RedisException e) {
            // Fail open: Redis is down, the optimistic lock (@Version) still protects the balance.
            log.warn("Account lock unavailable, falling back to optimistic locking only. accounts={}, cause={}",
                    accountIds, e.getMessage());
            return action.get();
        }

        if (!acquired) {
            log.warn("Timed out waiting for account lock. accounts={}, waitMs={}", accountIds, waitMs);
            throw new BaseException(ErrorCode.ACCOUNT_BUSY);
        }

        try {
            return action.get();
        } finally {
            try {
                lock.unlock();
            } catch (IllegalMonitorStateException | RedisException e) {
                // The lease was lost before we finished (e.g. long GC pause or failover).
                // The transaction has already committed or rolled back; @Version guarded it.
                log.warn("Account lock was no longer held at unlock. accounts={}, cause={}",
                        accountIds, e.getMessage());
            }
        }
    }
}
