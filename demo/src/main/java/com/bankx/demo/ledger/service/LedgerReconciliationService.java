package com.bankx.demo.ledger.service;

import com.bankx.demo.ledger.repository.LedgerEntryRepository;
import com.bankx.demo.ledger.vo.ReconciliationReport;
import com.bankx.demo.ledger.vo.ReconciliationReport.AccountMismatch;
import com.bankx.demo.ledger.vo.ReconciliationReport.UnbalancedTransaction;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Reconciliation: proves that Account.balance (the fast, mutable number) agrees with the
 * ledger (the append-only source of truth).
 *
 * Checks:
 *   1. every account: stored balance == credits - debits
 *   2. every transaction: total debits == total credits
 *   3. no transaction is missing its entries
 *
 * Runs nightly. With several app instances only one should run it, so the job takes a
 * Redis lock with waitTime 0 (others simply skip), the same idea as ShedLock.
 *
 * 中文：对账任务。余额是"快照"，分录是"事实"；每晚校验两者一致。多实例部署用 Redis 锁保证只跑一次。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LedgerReconciliationService {

    private static final String JOB_LOCK = "lock:job:ledger-reconciliation";

    private final LedgerEntryRepository ledgerEntryRepository;
    private final RedissonClient redissonClient;

    @Transactional(readOnly = true)
    public ReconciliationReport reconcile() {
        List<AccountMismatch> accounts = ledgerEntryRepository.findAccountBalanceMismatches().stream()
                .map(r -> new AccountMismatch((UUID) r[0], (BigDecimal) r[1], (BigDecimal) r[2]))
                .toList();
        List<UnbalancedTransaction> unbalanced = ledgerEntryRepository.findUnbalancedTransactions().stream()
                .map(r -> new UnbalancedTransaction((UUID) r[0], (BigDecimal) r[1], (BigDecimal) r[2]))
                .toList();
        List<UUID> missing = ledgerEntryRepository.findTransactionsWithoutEntries();
        return new ReconciliationReport(LocalDateTime.now(), accounts, unbalanced, missing);
    }

    @Scheduled(cron = "${bankx.ledger.reconciliation-cron:0 0 2 * * *}")
    public void scheduledReconciliation() {
        RLock lock = redissonClient.getLock(JOB_LOCK);
        boolean acquired;
        try {
            acquired = lock.tryLock();
        } catch (RedisException e) {
            // Read-only job: running it twice is harmless, so fail open
            log.warn("Reconciliation lock unavailable, running anyway: {}", e.getMessage());
            report(reconcile());
            return;
        }
        if (!acquired) {
            log.info("Ledger reconciliation already running on another instance, skipping");
            return;
        }
        try {
            report(reconcile());
        } finally {
            lock.unlock();
        }
    }

    private void report(ReconciliationReport r) {
        if (r.isClean()) {
            log.info("Ledger reconciliation clean");
        } else {
            log.error("Ledger reconciliation FAILED: accountMismatches={}, unbalancedTransactions={}, missingEntries={}",
                    r.accountMismatches().size(), r.unbalancedTransactions().size(), r.transactionsWithoutEntries().size());
        }
    }
}
