package com.bankx.demo.ledger.repository;

import com.bankx.demo.ledger.entity.LedgerEntry;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, UUID> {

    List<LedgerEntry> findByTransactionId(UUID transactionId);

    Page<LedgerEntry> findByAccountIdOrderByCreatedAtDesc(UUID accountId, Pageable pageable);

    /** Customer (liability) balance implied by the ledger: credits - debits. */
    @Query("""
            select coalesce(sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.CREDIT
                                     then e.amount else -e.amount end), 0)
            from LedgerEntry e
            where e.account.id = :accountId
            """)
    BigDecimal ledgerBalance(@Param("accountId") UUID accountId);

    /**
     * Accounts whose stored balance differs from the ledger.
     * Row: [accountId, storedBalance, ledgerBalance]
     */
    @Query("""
            select a.id, a.balance,
                   coalesce(sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.CREDIT
                                     then e.amount else -e.amount end), 0)
            from Account a
            left join LedgerEntry e on e.account = a
            group by a.id, a.balance
            having a.balance <> coalesce(sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.CREDIT
                                                  then e.amount else -e.amount end), 0)
            """)
    List<Object[]> findAccountBalanceMismatches();

    /**
     * Transactions whose debits and credits do not sum to the same amount.
     * Row: [transactionId, totalDebit, totalCredit]
     */
    @Query("""
            select e.transaction.id,
                   sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.DEBIT then e.amount else 0 end),
                   sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.CREDIT then e.amount else 0 end)
            from LedgerEntry e
            group by e.transaction.id
            having sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.DEBIT then e.amount else 0 end)
                <> sum(case when e.direction = com.bankx.demo.ledger.entity.EntryDirection.CREDIT then e.amount else 0 end)
            """)
    List<Object[]> findUnbalancedTransactions();

    /** Completed transactions that have no ledger entries at all (e.g. created before the ledger existed). */
    @Query("""
            select t.id from Transaction t
            where not exists (select 1 from LedgerEntry e where e.transaction = t)
            """)
    List<UUID> findTransactionsWithoutEntries();
}
