package com.bankx.demo.transaction.service.impl;

import com.bankx.demo.common.base.PageResult;
import com.bankx.demo.common.lock.AccountLockExecutor;
import com.bankx.demo.transaction.dto.DepositRequest;
import com.bankx.demo.transaction.dto.TransactionSearchRequest;
import com.bankx.demo.transaction.dto.TransferRequest;
import com.bankx.demo.transaction.dto.WithDrawRequest;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.vo.TransactionVo;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Decorator that takes the per-account distributed lock BEFORE entering the
 * @Transactional / @Retryable methods of {@link TransactionServiceImpl}.
 *
 * Because it is @Primary, every caller of TransactionService gets the locked version,
 * and the transaction (plus its retries) always commits before the lock is released.
 * The idempotency check runs inside the lock, so duplicate requests with the same key
 * queue up and then simply return the first result.
 *
 * 中文：装饰器模式，在事务代理外层加账户锁，保证"加锁 → 事务 → 提交 → 解锁"的顺序。
 */
@Primary
@Service
public class AccountLockingTransactionService implements TransactionService {

    private final TransactionService delegate;
    private final AccountLockExecutor lockExecutor;

    public AccountLockingTransactionService(TransactionServiceImpl delegate,
                                            AccountLockExecutor lockExecutor) {
        this.delegate = delegate;
        this.lockExecutor = lockExecutor;
    }

    @Override
    public TransactionVo deposit(UUID userId, DepositRequest request) {
        return lockExecutor.executeWithAccountLocks(
                Arrays.asList(request.getToAccountId()),
                () -> delegate.deposit(userId, request));
    }

    @Override
    public TransactionVo withdraw(UUID userId, WithDrawRequest request) {
        return lockExecutor.executeWithAccountLocks(
                Arrays.asList(request.getFromAccountId()),
                () -> delegate.withdraw(userId, request));
    }

    @Override
    public TransactionVo transfer(UUID userId, TransferRequest request) {
        return lockExecutor.executeWithAccountLocks(
                Arrays.asList(request.getFromAccountId(), request.getToAccountId()),
                () -> delegate.transfer(userId, request));
    }

    // Reversal is a rare admin operation whose accounts are only known after loading the
    // original transaction; it relies on @Version alone.
    @Override
    public TransactionVo reverseTransaction(UUID transactionId, UUID operatorUserId, String reason) {
        return delegate.reverseTransaction(transactionId, operatorUserId, reason);
    }

    // —— read-only methods: no lock ————————————————————————————————

    @Override
    public PageResult<TransactionVo> search(UUID userId, TransactionSearchRequest request, Pageable pageable) {
        return delegate.search(userId, request, pageable);
    }

    @Override
    public PageResult<TransactionVo> getAllTransactions(TransactionSearchRequest request, Pageable pageable) {
        return delegate.getAllTransactions(request, pageable);
    }

    @Override
    public List<TransactionVo> getTransactions(UUID userId, UUID accountId) {
        return delegate.getTransactions(userId, accountId);
    }

    @Override
    public List<TransactionVo> getAllTransactions() {
        return delegate.getAllTransactions();
    }
}
