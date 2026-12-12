package com.bankx.demo.transaction;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.transaction.dto.DepositRequest;
import com.bankx.demo.transaction.dto.TransferRequest;
import com.bankx.demo.transaction.entity.Transaction;
import com.bankx.demo.transaction.repository.TransactionRepository;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.vo.TransactionVo;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Concurrency tests for money movement. Not @Transactional on purpose: every
 * worker thread must run its own real transaction against committed data.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Transaction concurrency integration tests")
class TransactionConcurrencyIntegrationTest {

    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("1000.00");

    @Autowired private TransactionService transactionService;
    @Autowired private TransactionRepository transactionRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;

    @Test
    @DisplayName("Concurrent transfers in both directions keep the total balance and match the ledger")
    void concurrentTransfers_conserveTotalBalance() throws Exception {
        User alice = createUser();
        User bob = createUser();
        Account a = createAccount(alice);
        Account b = createAccount(bob);

        BigDecimal aToB = new BigDecimal("10.00");
        BigDecimal bToA = new BigDecimal("5.00");
        List<Callable<TransactionVo>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> transactionService.transfer(alice.getId(), transfer(a, b, aToB, UUID.randomUUID().toString())));
            tasks.add(() -> transactionService.transfer(bob.getId(), transfer(b, a, bToA, UUID.randomUUID().toString())));
        }

        List<Future<TransactionVo>> results = runConcurrently(tasks);

        // Optimistic locking may give up after the bounded retries; that is allowed.
        // What must never happen is a lost update or money created / destroyed.
        int succeededAToB = 0;
        int succeededBToA = 0;
        for (Future<TransactionVo> f : results) {
            try {
                TransactionVo vo = f.get();
                if (vo.getFromAccountId().equals(a.getId())) succeededAToB++; else succeededBToA++;
            } catch (Exception ignored) {
                // failed after retries: rolled back, must not affect balances
            }
        }

        BigDecimal balanceA = accountRepository.findById(a.getId()).orElseThrow().getBalance();
        BigDecimal balanceB = accountRepository.findById(b.getId()).orElseThrow().getBalance();

        assertThat(succeededAToB + succeededBToA).isPositive();
        assertThat(balanceA.add(balanceB)).isEqualByComparingTo(INITIAL_BALANCE.multiply(BigDecimal.TWO));
        assertThat(balanceA).isEqualByComparingTo(INITIAL_BALANCE
                .subtract(aToB.multiply(BigDecimal.valueOf(succeededAToB)))
                .add(bToA.multiply(BigDecimal.valueOf(succeededBToA))));
        assertThat(transactionRepository.findAllByAccountId(a.getId()))
                .hasSize(succeededAToB + succeededBToA);
    }

    @Test
    @DisplayName("Concurrent retries with the same idempotency key credit the account exactly once")
    void concurrentDeposits_sameIdempotencyKey_appliedOnce() throws Exception {
        User alice = createUser();
        Account a = createAccount(alice);
        String key = UUID.randomUUID().toString();
        BigDecimal amount = new BigDecimal("50.00");

        List<Callable<TransactionVo>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> transactionService.deposit(alice.getId(), deposit(a, amount, key)));
        }

        List<Future<TransactionVo>> results = runConcurrently(tasks);

        List<UUID> returnedIds = new ArrayList<>();
        for (Future<TransactionVo> f : results) {
            try {
                returnedIds.add(f.get().getId());
            } catch (Exception ignored) {
                // a caller may still lose after the bounded retries; it must not double-credit
            }
        }

        Transaction stored = transactionRepository.findByIdempotencyKey(key).orElseThrow();
        assertThat(transactionRepository.findAllByAccountId(a.getId())).hasSize(1);
        assertThat(accountRepository.findById(a.getId()).orElseThrow().getBalance())
                .isEqualByComparingTo(INITIAL_BALANCE.add(amount));
        assertThat(returnedIds).isNotEmpty().allMatch(id -> id.equals(stored.getId()));
    }

    @Test
    @DisplayName("The unique constraint stops one key from being applied to two different accounts at once")
    void concurrentDeposits_sameKeyDifferentAccounts_onlyOneApplied() throws Exception {
        // Same key, different rows: the account @Version cannot serialize these two requests,
        // so only the unique constraint on idempotency_key prevents both from committing.
        User alice = createUser();
        Account checking = createAccount(alice);
        Account saving = createAccount(alice);
        String key = UUID.randomUUID().toString();
        BigDecimal amount = new BigDecimal("50.00");

        List<Callable<TransactionVo>> tasks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            tasks.add(() -> transactionService.deposit(alice.getId(), deposit(checking, amount, key)));
            tasks.add(() -> transactionService.deposit(alice.getId(), deposit(saving, amount, key)));
        }

        runConcurrently(tasks);

        BigDecimal total = accountRepository.findById(checking.getId()).orElseThrow().getBalance()
                .add(accountRepository.findById(saving.getId()).orElseThrow().getBalance());
        assertThat(total).isEqualByComparingTo(INITIAL_BALANCE.multiply(BigDecimal.TWO).add(amount));
        assertThat(transactionRepository.findAllByAccountId(checking.getId()).size()
                + transactionRepository.findAllByAccountId(saving.getId()).size()).isEqualTo(1);
    }

    @Test
    @DisplayName("An idempotency key already used by another user is rejected")
    void idempotencyKey_reusedByAnotherUser_isRejected() {
        User alice = createUser();
        User mallory = createUser();
        Account a = createAccount(alice);
        Account m = createAccount(mallory);
        String key = UUID.randomUUID().toString();

        transactionService.deposit(alice.getId(), deposit(a, new BigDecimal("10.00"), key));

        assertThatThrownBy(() -> transactionService.deposit(mallory.getId(), deposit(m, new BigDecimal("10.00"), key)))
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getErrorCode())
                .isEqualTo(ErrorCode.DUPLICATE_REQUEST);
        assertThat(accountRepository.findById(m.getId()).orElseThrow().getBalance())
                .isEqualByComparingTo(INITIAL_BALANCE);
    }

    @Test
    @DisplayName("One key stands for one transaction: a retry returns it, a changed request is rejected")
    void idempotencyKey_reusedWithDifferentContents_isRejected() {
        User alice = createUser();
        Account a = createAccount(alice);
        Account b = createAccount(createUser());
        Account c = createAccount(createUser());
        String key = UUID.randomUUID().toString();
        BigDecimal ten = new BigDecimal("10.00");

        UUID first = transactionService.transfer(alice.getId(), transfer(a, b, ten, key)).getId();
        // A genuine retry, even if the client writes the amount differently
        assertThat(transactionService.transfer(alice.getId(), transfer(a, b, new BigDecimal("10"), key)).getId())
                .isEqualTo(first);

        assertKeyRejected(() -> transactionService.transfer(alice.getId(), transfer(a, b, new BigDecimal("99.00"), key)));
        assertKeyRejected(() -> transactionService.transfer(alice.getId(), transfer(a, c, ten, key)));
        assertKeyRejected(() -> transactionService.deposit(alice.getId(), deposit(a, ten, key)));

        assertThat(accountRepository.findById(a.getId()).orElseThrow().getBalance())
                .isEqualByComparingTo(INITIAL_BALANCE.subtract(ten));
        assertThat(accountRepository.findById(c.getId()).orElseThrow().getBalance())
                .isEqualByComparingTo(INITIAL_BALANCE);
    }

    // ─── helpers ────────────────────────────────────────────

    private static void assertKeyRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BaseException.class)
                .extracting(e -> ((BaseException) e).getErrorCode())
                .isEqualTo(ErrorCode.DUPLICATE_REQUEST);
    }

    private List<Future<TransactionVo>> runConcurrently(List<Callable<TransactionVo>> tasks) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransactionVo>> futures = new ArrayList<>();
        for (Callable<TransactionVo> task : tasks) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                return task.call();
            }));
        }
        ready.await();
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        return futures;
    }

    private User createUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("user_" + suffix);
        user.setEmail("user_" + suffix + "@bankx.com");
        user.setPasswordHash("not-used-in-this-test");
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        return userRepository.save(user);
    }

    private Account createAccount(User owner) {
        Account account = new Account();
        account.setAccountNumber(String.format("%016d", java.util.concurrent.ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        account.setAccountType(AccountType.CHECKING);
        account.setBalance(INITIAL_BALANCE);
        account.setCurrency(CurrencyEnum.USD);
        account.setStatus(AccountStatus.ACTIVE);
        account.setUser(owner);
        return accountRepository.save(account);
    }

    private TransferRequest transfer(Account from, Account to, BigDecimal amount, String key) {
        TransferRequest req = new TransferRequest();
        req.setFromAccountId(from.getId());
        req.setToAccountId(to.getId());
        req.setAmount(amount);
        req.setCurrency(CurrencyEnum.USD);
        req.setIdempotencyKey(key);
        return req;
    }

    private DepositRequest deposit(Account to, BigDecimal amount, String key) {
        DepositRequest req = new DepositRequest();
        req.setToAccountId(to.getId());
        req.setAmount(amount);
        req.setCurrency(CurrencyEnum.USD);
        req.setIdempotencyKey(key);
        return req;
    }
}
