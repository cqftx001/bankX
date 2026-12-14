package com.bankx.demo.transaction;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.ledger.service.LedgerReconciliationService;
import com.bankx.demo.ledger.vo.ReconciliationReport;
import com.bankx.demo.transaction.dto.DepositRequest;
import com.bankx.demo.transaction.dto.TransferRequest;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.vo.TransactionVo;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import jakarta.validation.Validator;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The rules a transfer must keep, seen from the people involved. Alice has 100, Bob has 40. */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Transfer rules")
class TransferRulesIntegrationTest {

    @Autowired private TransactionService transactions;
    @Autowired private LedgerReconciliationService reconciliation;
    @Autowired private AccountRepository accounts;
    @Autowired private UserRepository users;
    @Autowired private Validator validator;

    private User alice;
    private User bob;
    private Account a;
    private Account b;

    @BeforeEach
    void openAccounts() {
        alice = createUser();
        bob = createUser();
        a = createAccount(alice);
        b = createAccount(bob);
        deposit(alice, a, "100");
        deposit(bob, b, "40");
    }

    @Test
    @DisplayName("An amount in another currency is refused, not booked one to one")
    void anotherCurrencyIsRefused() {
        TransferRequest yen = transfer("50");
        yen.setCurrency(CurrencyEnum.JPY);
        assertRefused(ErrorCode.INVALID_REQUEST, () -> transactions.transfer(alice.getId(), yen));
        assertBalances("100", "40");
    }

    @Test
    @DisplayName("Fractions of a cent are refused, not rounded silently")
    void fractionsOfACentAreRefused() {
        assertThat(validator.validate(transfer("10.005"))).extracting(v -> v.getPropertyPath().toString())
                .containsExactly("amount");
        assertThat(validator.validate(transfer("10.05"))).isEmpty();
    }

    @Test
    @DisplayName("Each side of a transfer sees its own balance only")
    void aBalanceIsShownToItsOwnerOnly() {
        TransferRequest request = transfer("50");
        assertThat(transactions.transfer(alice.getId(), request).getBalanceAfter()).isEqualByComparingTo("50");
        assertThat(transactions.transfer(alice.getId(), request).getBalanceAfter()).isEqualByComparingTo("50"); // replay
        assertThat(lastSeenBy(alice, a).getBalanceAfter()).isEqualByComparingTo("50");
        assertThat(lastSeenBy(bob, b).getBalanceAfter()).isNull();
        assertBalances("50", "90");
    }

    @Test
    @DisplayName("A reversal never takes an account below zero")
    void aReversalNeedsTheMoney() {
        UUID transfer = transactions.transfer(alice.getId(), transfer("50")).getId();
        TransferRequest spend = transfer("80");
        spend.setFromAccountId(b.getId());
        spend.setToAccountId(a.getId());
        transactions.transfer(bob.getId(), spend); // Bob keeps 10 of the 50
        assertRefused(ErrorCode.INSUFFICIENT_FUNDS,
                () -> transactions.reverseTransaction(transfer, UUID.randomUUID(), "wrong payee"));
        assertBalances("130", "10");
    }

    @Test
    @DisplayName("Two admins reversing the same transfer at once move the money back once")
    void aTransferIsReversedOnce() throws Exception {
        UUID transfer = transactions.transfer(alice.getId(), transfer("50")).getId();
        List<Future<TransactionVo>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> transactions.reverseTransaction(transfer, UUID.randomUUID(), "wrong payee")));
            }
        }
        assertThat(results).filteredOn(r -> r.state() == Future.State.SUCCESS).hasSize(1);
        assertBalances("100", "40");
    }

    @Test
    @DisplayName("Reconciliation raises no false alarm while transfers are running")
    void reconciliationIsQuietDuringTransfers() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        int checks = 0;
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<?> traffic = pool.submit(() -> {
                for (int i = 0; i < 300; i++) transactions.transfer(alice.getId(), transfer("0.10"));
                done.set(true);
            });
            while (!done.get() && !traffic.isDone()) {
                ReconciliationReport report = reconciliation.reconcile();
                // Other tests open accounts without a ledger entry, so look at these two only
                assertThat(report.accountMismatches())
                        .noneMatch(m -> Set.of(a.getId(), b.getId()).contains(m.accountId()));
                assertThat(report.unbalancedTransactions()).isEmpty();
                checks++;
            }
            traffic.get();
        }
        assertThat(checks).isGreaterThan(5);
        assertBalances("70", "70");
    }

    private void assertRefused(ErrorCode code, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getErrorCode()).isEqualTo(code);
    }

    private void assertBalances(String ofAlice, String ofBob) {
        assertThat(accounts.findById(a.getId()).orElseThrow().getBalance()).isEqualByComparingTo(ofAlice);
        assertThat(accounts.findById(b.getId()).orElseThrow().getBalance()).isEqualByComparingTo(ofBob);
    }

    private TransactionVo lastSeenBy(User user, Account account) {
        return transactions.getTransactions(user.getId(), account.getId()).stream()
                .filter(t -> t.getFromAccountId() != null).findFirst().orElseThrow();
    }

    private TransferRequest transfer(String amount) {
        TransferRequest r = new TransferRequest();
        r.setFromAccountId(a.getId());
        r.setToAccountId(b.getId());
        r.setAmount(new BigDecimal(amount));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(UUID.randomUUID().toString());
        return r;
    }

    private void deposit(User owner, Account account, String amount) {
        DepositRequest r = new DepositRequest();
        r.setToAccountId(account.getId());
        r.setAmount(new BigDecimal(amount));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(UUID.randomUUID().toString());
        transactions.deposit(owner.getId(), r);
    }

    private User createUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("user_" + suffix);
        user.setEmail("user_" + suffix + "@example.invalid");
        user.setPasswordHash("not-used-in-this-test");
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        return users.save(user);
    }

    private Account createAccount(User owner) {
        Account account = new Account();
        account.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        account.setAccountType(AccountType.CHECKING);
        account.setBalance(BigDecimal.ZERO);
        account.setCurrency(CurrencyEnum.USD);
        account.setStatus(AccountStatus.ACTIVE);
        account.setUser(owner);
        return accounts.save(account);
    }
}
