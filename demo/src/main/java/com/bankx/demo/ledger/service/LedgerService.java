package com.bankx.demo.ledger.service;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.ledger.entity.EntryDirection;
import com.bankx.demo.ledger.entity.LedgerAccountType;
import com.bankx.demo.ledger.entity.LedgerEntry;
import com.bankx.demo.ledger.repository.LedgerEntryRepository;
import com.bankx.demo.transaction.entity.Transaction;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * Posts double-entry ledger entries for a money movement.
 *
 * One rule covers every transaction type, derived from the transaction's from/to accounts:
 *   from = customer account ? DEBIT that customer : DEBIT CASH_CLEARING (money enters the bank)
 *   to   = customer account ? CREDIT that customer : CREDIT CASH_CLEARING (money leaves the bank)
 *
 *   DEPOSIT   (to only)        DEBIT cash            / CREDIT customer
 *   WITHDRAW  (from only)      DEBIT customer        / CREDIT cash
 *   TRANSFER  (from and to)    DEBIT from-customer   / CREDIT to-customer
 *   REVERSAL  built with swapped from/to, so it naturally posts the mirror entries
 *
 * Must run inside the caller's transaction (MANDATORY), so the balance update, the
 * transaction row and its ledger entries commit or roll back together.
 *
 * 中文：按交易的 from/to 统一生成借贷分录；必须在调用方事务内执行，余额、流水、分录同生共死。
 */
@Service
@RequiredArgsConstructor
public class LedgerService {

    private final LedgerEntryRepository ledgerEntryRepository;

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerEntry> record(Transaction tx) {
        if (tx.getAmount() == null || tx.getAmount().signum() <= 0) {
            throw new IllegalStateException("Ledger amount must be positive: " + tx.getAmount());
        }
        LedgerEntry debit = leg(tx, tx.getFromAccount(), EntryDirection.DEBIT);
        LedgerEntry credit = leg(tx, tx.getToAccount(), EntryDirection.CREDIT);
        List<LedgerEntry> legs = List.of(debit, credit);
        assertBalanced(legs);
        return ledgerEntryRepository.saveAll(legs);
    }

    private LedgerEntry leg(Transaction tx, Account customerAccount, EntryDirection direction) {
        LedgerEntry e = new LedgerEntry();
        e.setTransaction(tx);
        e.setAccount(customerAccount);
        e.setLedgerAccount(customerAccount == null ? LedgerAccountType.CASH_CLEARING : LedgerAccountType.CUSTOMER);
        e.setDirection(direction);
        e.setAmount(tx.getAmount());
        e.setCurrency(tx.getCurrency());
        return e;
    }

    /** The defining invariant of double-entry bookkeeping: total debits == total credits. */
    static void assertBalanced(List<LedgerEntry> legs) {
        BigDecimal debits = BigDecimal.ZERO;
        BigDecimal credits = BigDecimal.ZERO;
        for (LedgerEntry e : legs) {
            if (e.getDirection() == EntryDirection.DEBIT) debits = debits.add(e.getAmount());
            else credits = credits.add(e.getAmount());
        }
        if (debits.compareTo(credits) != 0) {
            throw new IllegalStateException("Unbalanced posting: debits=" + debits + ", credits=" + credits);
        }
    }
}
