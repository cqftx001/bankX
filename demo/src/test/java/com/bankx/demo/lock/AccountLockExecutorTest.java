package com.bankx.demo.lock;

import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.lock.AccountLockExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisConnectionException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the lock's edge cases: timeout, Redis down, lost lease, lock ordering.
 * 中文：用 Mockito 覆盖锁的边界情况（超时、Redis 宕机、锁丢失、加锁顺序）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AccountLockExecutor")
class AccountLockExecutorTest {

    @Mock private RedissonClient redissonClient;
    @Mock private RLock lock;

    private AccountLockExecutor executor;

    @BeforeEach
    void setUp() {
        executor = new AccountLockExecutor(redissonClient);
        ReflectionTestUtils.setField(executor, "waitMs", 100L);
    }

    @Test
    @DisplayName("runs the action while holding the lock, then unlocks")
    void happyPath() throws Exception {
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);

        String result = executor.executeWithAccountLocks(List.of(UUID.randomUUID()), () -> "done");

        assertThat(result).isEqualTo("done");
        InOrder order = inOrder(lock);
        order.verify(lock).tryLock(100L, TimeUnit.MILLISECONDS);
        order.verify(lock).unlock();
    }

    @Test
    @DisplayName("lock wait timeout -> ACCOUNT_BUSY, action never runs")
    void timeout_throwsAccountBusy() throws Exception {
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);
        AtomicBoolean ran = new AtomicBoolean(false);

        assertThatThrownBy(() -> executor.executeWithAccountLocks(List.of(UUID.randomUUID()),
                () -> { ran.set(true); return null; }))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACCOUNT_BUSY);
        assertThat(ran).isFalse();
        verify(lock, never()).unlock();
    }

    @Test
    @DisplayName("Redis unreachable -> fail open: action still runs (DB @Version protects it)")
    void redisDown_failsOpen() throws Exception {
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class)))
                .thenThrow(new RedisConnectionException("connection refused"));

        String result = executor.executeWithAccountLocks(List.of(UUID.randomUUID()), () -> "done");

        assertThat(result).isEqualTo("done");
        verify(lock, never()).unlock();
    }

    @Test
    @DisplayName("lease lost before unlock -> result still returned, error only logged")
    void leaseLost_atUnlock_isSwallowed() throws Exception {
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
        doThrow(new IllegalMonitorStateException("not locked by current thread")).when(lock).unlock();

        String result = executor.executeWithAccountLocks(List.of(UUID.randomUUID()), () -> "done");

        assertThat(result).isEqualTo("done");
    }

    @Test
    @DisplayName("the action's own exception propagates and the lock is still released")
    void actionThrows_lockReleased() throws Exception {
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);

        assertThatThrownBy(() -> executor.executeWithAccountLocks(List.of(UUID.randomUUID()),
                () -> { throw new BaseException(ErrorCode.INSUFFICIENT_FUNDS); }))
                .isInstanceOf(BaseException.class);
        verify(lock).unlock();
    }

    @Test
    @DisplayName("two accounts are locked in sorted order regardless of transfer direction (no deadlock)")
    void multipleAccounts_lockedInSortedOrder() throws Exception {
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID high = UUID.fromString("00000000-0000-0000-0000-000000000002");
        RLock lowLock = org.mockito.Mockito.mock(RLock.class);
        RLock highLock = org.mockito.Mockito.mock(RLock.class);
        when(redissonClient.getLock("lock:account:" + low)).thenReturn(lowLock);
        when(redissonClient.getLock("lock:account:" + high)).thenReturn(highLock);
        when(redissonClient.getMultiLock(any(RLock[].class))).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);

        // transfer high -> low: caller passes (from=high, to=low)
        executor.executeWithAccountLocks(Arrays.asList(high, low), () -> null);

        verify(redissonClient).getMultiLock(new RLock[]{lowLock, highLock});
        verify(lock).unlock();
    }

    @Test
    @DisplayName("same account twice is locked once (deduplicated)")
    void duplicateIds_lockedOnce() throws Exception {
        UUID id = UUID.randomUUID();
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);

        executor.executeWithAccountLocks(Arrays.asList(id, id), () -> null);

        verify(redissonClient).getLock("lock:account:" + id);
        verify(redissonClient, never()).getMultiLock(any(RLock[].class));
    }
}
