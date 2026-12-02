package com.bankx.demo.transaction.entity;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.common.base.BaseEntity;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.TransactionStatus;
import com.bankx.demo.common.enums.TransactionType;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

@Getter
@Setter
@Entity
@Table(
        name = "transactions",
        uniqueConstraints = {
                // Database-level guarantee: one transaction per idempotency key.
                // NULLs are allowed (e.g. reversals) and never conflict with each other.
                @UniqueConstraint(name = "uk_tx_idempotency_key", columnNames = "idempotency_key")
        },
        indexes = {
                @Index(name = "idx_tx_created_at",    columnList = "created_at"),
                @Index(name = "idx_tx_amount",        columnList = "amount"),
                @Index(name = "idx_tx_type",          columnList = "type"),
                @Index(name = "idx_tx_status",        columnList = "status"),
                @Index(name = "idx_tx_from_account",  columnList = "from_account_id"),
                @Index(name = "idx_tx_to_account",    columnList = "to_account_id")
        }
)
@Schema(description = "Transaction Entity")
public class Transaction extends BaseEntity {

    @Column(name = "transaction_number", nullable = false, unique = true, length = 15)
    private String transactionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 30)
    private TransactionType transactionType;

    @Column(name = "amount", nullable = false, precision = 19, scale = 4)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private TransactionStatus transactionStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "currency", nullable = false, length = 10)
    private CurrencyEnum currency;

    @Column(name = "balance_after", nullable = false, precision = 19, scale = 4)
    private BigDecimal balanceAfter;

    @Column(name = "description", nullable = true, length = 255)
    private String description;

    @Column(name = "idempotency_key", nullable = true, length = 100)
    private String idempotencyKey;

    //  Relations
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "from_account_id", nullable = true)
    private Account fromAccount;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "to_account_id", nullable = true)
    private Account toAccount;

    @Column(name = "reversed", nullable = false)
    private Boolean reversed = false;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "original_transaction_id")
    private Transaction originalTransaction;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reversal_transaction_id")
    private Transaction reversalTransaction;

    @Column(name = "reversal_reason", length = 255)
    private String reversalReason;

    @Column(name = "reversed_at")
    private LocalDateTime reversedAt;

    @Column(name = "reversed_by")
    private UUID reversedBy;
}
