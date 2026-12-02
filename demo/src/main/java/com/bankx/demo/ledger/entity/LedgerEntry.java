package com.bankx.demo.ledger.entity;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.transaction.entity.Transaction;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Immutable;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One leg of a double-entry posting. Every business transaction produces at least one DEBIT
 * and one CREDIT whose amounts sum to the same total. Entries are append-only: a mistake is
 * corrected with a reversal that posts mirror entries, never by editing a row.
 *
 * 中文：复式记账的一条分录。每笔交易至少一借一贷且借贷相等；只追加不修改，错账用冲正分录更正。
 */
@Getter
@Setter
@Entity
@Immutable
@Table(name = "ledger_entries", indexes = {
        @Index(name = "idx_ledger_account", columnList = "account_id"),
        @Index(name = "idx_ledger_transaction", columnList = "transaction_id")
})
public class LedgerEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "transaction_id", nullable = false, updatable = false)
    private Transaction transaction;

    /** Null for CASH_CLEARING entries. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "account_id", updatable = false)
    private Account account;

    @Enumerated(EnumType.STRING)
    @Column(name = "ledger_account", nullable = false, length = 20, updatable = false)
    private LedgerAccountType ledgerAccount;

    @Enumerated(EnumType.STRING)
    @Column(name = "direction", nullable = false, length = 10, updatable = false)
    private EntryDirection direction;

    @Column(name = "amount", nullable = false, precision = 19, scale = 4, updatable = false)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "currency", nullable = false, length = 10, updatable = false)
    private CurrencyEnum currency;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
