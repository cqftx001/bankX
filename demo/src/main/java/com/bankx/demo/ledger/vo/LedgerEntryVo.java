package com.bankx.demo.ledger.vo;

import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.ledger.entity.EntryDirection;
import com.bankx.demo.ledger.entity.LedgerAccountType;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record LedgerEntryVo(
        UUID id,
        UUID transactionId,
        UUID accountId,
        LedgerAccountType ledgerAccount,
        EntryDirection direction,
        BigDecimal amount,
        CurrencyEnum currency,
        LocalDateTime createdAt
) {}
