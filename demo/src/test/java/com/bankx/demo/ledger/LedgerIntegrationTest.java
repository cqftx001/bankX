package com.bankx.demo.ledger;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.ledger.entity.EntryDirection;
import com.bankx.demo.ledger.entity.LedgerAccountType;
import com.bankx.demo.ledger.entity.LedgerEntry;
import com.bankx.demo.ledger.repository.LedgerEntryRepository;
import com.bankx.demo.ledger.service.LedgerReconciliationService;
import com.bankx.demo.ledger.vo.ReconciliationReport;
import com.bankx.demo.transaction.dto.DepositRequest;
import com.bankx.demo.transaction.dto.TransferRequest;
import com.bankx.demo.transaction.dto.WithDrawRequest;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.vo.TransactionVo;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Double-entry ledger end to end: every money movement posts balanced entries, the ledger
 * agrees with stored balances, reversals post mirror entries, and reconciliation catches drift.
 * 中文：复式记账端到端测试。
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Double-entry ledger")
class LedgerIntegrationTest {

    @Autowired private TransactionService transactionService;
    @Autowired private LedgerEntryRepository ledgerEntryRepository;
    @Autowired private LedgerReconciliationService reconciliationService;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private TransactionTemplate txTemplate;

    @Test
    @DisplayName("deposit: DEBIT cash clearing / CREDIT customer")
    void deposit_postsCashToCustomer() {
        User u = createUser();
        Account a = createAccount(u);

        TransactionVo tx = transactionService.deposit(u.getId(), deposit(a, "100.00"));

        List<LedgerEntry> legs = legs(tx.getId());
        assertThat(legs).hasSize(2);
        assertThat(legs).anySatisfy(e -> {
            assertThat(e.getDirection()).isEqualTo(EntryDirection.DEBIT);
            assertThat(e.getLedgerAccount()).isEqualTo(LedgerAccountType.CASH_CLEARING);
            assertThat(e.getAccount()).isNull();
        });
        assertThat(legs).anySatisfy(e -> {
            assertThat(e.getDirection()).isEqualTo(EntryDirection.CREDIT);
            assertThat(e.getLedgerAccount()).isEqualTo(LedgerAccountType.CUSTOMER);
        });
        assertThat(ledgerEntryRepository.ledgerBalance(a.getId())).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("deposit, withdraw, transfer, reversal: ledger always matches stored balances and every posting balances")
    void fullFlow_ledgerMatchesBalances() {
        User alice = createUser();
        User bob = createUser();
        Account a = createAccount(alice);
        Account b = createAccount(bob);

        transactionService.deposit(alice.getId(), deposit(a, "100.00"));
        transactionService.withdraw(alice.getId(), withdraw(a, "30.00"));
        TransactionVo transfer = transactionService.transfer(alice.getId(), transfer(a, b, "20.00"));

        assertLedgerMatches(a, "50.00");
        assertLedgerMatches(b, "20.00");

        // Reversal posts the mirror entries: DEBIT bob / CREDIT alice
        TransactionVo reversal = transactionService.reverseTransaction(transfer.getId(), UUID.randomUUID(), "customer dispute");
        List<LedgerEntry> mirror = legs(reversal.getId());
        assertThat(mirror).anySatisfy(e -> {
            assertThat(e.getDirection()).isEqualTo(EntryDirection.DEBIT);
            assertThat(e.getAccount().getId()).isEqualTo(b.getId());
        });
        assertThat(mirror).anySatisfy(e -> {
            assertThat(e.getDirection()).isEqualTo(EntryDirection.CREDIT);
            assertThat(e.getAccount().getId()).isEqualTo(a.getId());
        });

        assertLedgerMatches(a, "70.00");
        assertLedgerMatches(b, "0.00");

        ReconciliationReport report = reconciliationService.reconcile();
        assertThat(report.accountMismatches()).noneMatch(m -> m.accountId().equals(a.getId()) || m.accountId().equals(b.getId()));
        assertThat(report.unbalancedTransactions()).isEmpty();
    }

    @Test
    @DisplayName("reconciliation flags an account whose balance was changed without a ledger posting")
    void reconciliation_detectsDrift() {
        User u = createUser();
        Account a = createAccount(u);
        transactionService.deposit(u.getId(), deposit(a, "100.00"));

        // Simulate a bug / manual DB edit that bypasses the ledger
        txTemplate.executeWithoutResult(s -> {
            Account fresh = accountRepository.findById(a.getId()).orElseThrow();
            fresh.setBalance(new BigDecimal("999.00"));
            accountRepository.save(fresh);
        });

        ReconciliationReport report = reconciliationService.reconcile();
        assertThat(report.isClean()).isFalse();
        assertThat(report.accountMismatches()).anySatisfy(m -> {
            assertThat(m.accountId()).isEqualTo(a.getId());
            assertThat(m.storedBalance()).isEqualByComparingTo("999.00");
            assertThat(m.ledgerBalance()).isEqualByComparingTo("100.00");
        });
    }

    // ─── helpers ────────────────────────────────────────────

    private List<LedgerEntry> legs(UUID txId) {
        return txTemplate.execute(s -> {
            List<LedgerEntry> list = ledgerEntryRepository.findByTransactionId(txId);
            list.forEach(e -> { if (e.getAccount() != null) e.getAccount().getId(); });
            return list;
        });
    }

    private void assertLedgerMatches(Account account, String expected) {
        BigDecimal stored = accountRepository.findById(account.getId()).orElseThrow().getBalance();
        BigDecimal ledger = ledgerEntryRepository.ledgerBalance(account.getId());
        assertThat(stored).isEqualByComparingTo(expected);
        assertThat(ledger).isEqualByComparingTo(stored);
    }

    private User createUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("ledger_" + suffix);
        user.setEmail("ledger_" + suffix + "@bankx.com");
        user.setPasswordHash("not-used");
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        return userRepository.save(user);
    }

    /** Opens with zero balance, like AccountServiceImpl.createAccount, so the ledger starts in sync. */
    private Account createAccount(User owner) {
        Account account = new Account();
        account.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        account.setAccountType(AccountType.CHECKING);
        account.setBalance(BigDecimal.ZERO);
        account.setCurrency(CurrencyEnum.USD);
        account.setStatus(AccountStatus.ACTIVE);
        account.setUser(owner);
        return accountRepository.save(account);
    }

    private DepositRequest deposit(Account to, String amount) {
        DepositRequest r = new DepositRequest();
        r.setToAccountId(to.getId());
        r.setAmount(new BigDecimal(amount));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(UUID.randomUUID().toString());
        return r;
    }

    private WithDrawRequest withdraw(Account from, String amount) {
        WithDrawRequest r = new WithDrawRequest();
        r.setFromAccountId(from.getId());
        r.setAmount(new BigDecimal(amount));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(UUID.randomUUID().toString());
        return r;
    }

    private TransferRequest transfer(Account from, Account to, String amount) {
        TransferRequest r = new TransferRequest();
        r.setFromAccountId(from.getId());
        r.setToAccountId(to.getId());
        r.setAmount(new BigDecimal(amount));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(UUID.randomUUID().toString());
        return r;
    }
}
