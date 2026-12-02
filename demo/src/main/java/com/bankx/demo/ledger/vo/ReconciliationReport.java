package com.bankx.demo.ledger.vo;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Result of comparing stored balances with the ledger.
 * 中文：对账结果。clean = 三类问题都为空。
 */
public record ReconciliationReport(
        LocalDateTime checkedAt,
        List<AccountMismatch> accountMismatches,
        List<UnbalancedTransaction> unbalancedTransactions,
        List<UUID> transactionsWithoutEntries
) {
    public boolean isClean() {
        return accountMismatches.isEmpty() && unbalancedTransactions.isEmpty() && transactionsWithoutEntries.isEmpty();
    }

    public record AccountMismatch(UUID accountId, BigDecimal storedBalance, BigDecimal ledgerBalance) {}

    public record UnbalancedTransaction(UUID transactionId, BigDecimal totalDebit, BigDecimal totalCredit) {}
}
