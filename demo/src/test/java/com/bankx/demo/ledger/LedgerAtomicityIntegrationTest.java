package com.bankx.demo.ledger;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.ledger.service.LedgerService;
import com.bankx.demo.transaction.dto.DepositRequest;
import com.bankx.demo.transaction.repository.TransactionRepository;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * If posting to the ledger fails, the balance change and the transaction row must roll back too.
 * 中文：分录写入失败时，余额和流水必须一起回滚（同一个数据库事务）。
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Ledger atomicity")
class LedgerAtomicityIntegrationTest {

    @MockitoSpyBean private LedgerService ledgerService;
    @Autowired private TransactionService transactionService;
    @Autowired private TransactionRepository transactionRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private TransactionTemplate txTemplate;

    @Test
    @DisplayName("ledger failure rolls back the balance update and the transaction row")
    void ledgerFailure_rollsBackEverything() {
        User u = new User();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        u.setUsername("atom_" + suffix);
        u.setEmail("atom_" + suffix + "@bankx.com");
        u.setPasswordHash("x");
        u.setPhone("5550000000");
        u.setStatus(UserStatus.ACTIVE);
        userRepository.save(u);

        Account a = new Account();
        a.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        a.setAccountType(AccountType.CHECKING);
        a.setBalance(BigDecimal.ZERO);
        a.setCurrency(CurrencyEnum.USD);
        a.setStatus(AccountStatus.ACTIVE);
        a.setUser(u);
        accountRepository.save(a);

        // record() is MANDATORY-transactional, so even the stubbing call must happen inside a transaction
        txTemplate.executeWithoutResult(status ->
                doThrow(new IllegalStateException("ledger down")).when(ledgerService).record(any()));

        String key = UUID.randomUUID().toString();
        DepositRequest r = new DepositRequest();
        r.setToAccountId(a.getId());
        r.setAmount(new BigDecimal("100.00"));
        r.setCurrency(CurrencyEnum.USD);
        r.setIdempotencyKey(key);

        assertThatThrownBy(() -> transactionService.deposit(u.getId(), r)).hasMessageContaining("ledger down");

        assertThat(accountRepository.findById(a.getId()).orElseThrow().getBalance()).isEqualByComparingTo("0");
        assertThat(transactionRepository.findByIdempotencyKey(key)).isEmpty();
    }
}
