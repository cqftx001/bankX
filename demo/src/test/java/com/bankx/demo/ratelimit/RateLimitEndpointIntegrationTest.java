package com.bankx.demo.ratelimit;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.security.model.CustomUserDetails;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end rate limiting through the real HTTP stack: interceptor, login lockout,
 * 429 status and Retry-After header.
 * 中文：通过 MockMvc 走完整链路，验证 429 和 Retry-After。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("Rate limiting on HTTP endpoints")
class RateLimitEndpointIntegrationTest {

    private static final String PASSWORD = "Str0ngP@ss!";

    @Autowired private MockMvc mockMvc;
    @Autowired private StringRedisTemplate redisTemplate;
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private PasswordEncoder passwordEncoder;

    @BeforeEach
    void clearIpBuckets() {
        // MockMvc requests all come from 127.0.0.1, so IP buckets would leak across tests.
        redisTemplate.delete(SuperConstant.REDIS_RATE_LIMIT_PREFIX + "login:ip:127.0.0.1");
    }

    @Test
    @DisplayName("5 wrong passwords lock the email: 6th attempt gets 429 even with the right password")
    void loginLockout_afterFiveFailures() throws Exception {
        User user = createUser(PASSWORD);

        for (int i = 0; i < SuperConstant.LOGIN_MAX_FAILURES; i++) {
            login(user.getEmail(), "wrong-password").andExpect(status().isUnauthorized());
        }

        login(user.getEmail(), PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.code").value("3000"));
    }

    @Test
    @DisplayName("a successful login clears earlier failures")
    void successfulLogin_resetsFailures() throws Exception {
        User user = createUser(PASSWORD);

        for (int i = 0; i < SuperConstant.LOGIN_MAX_FAILURES - 1; i++) {
            login(user.getEmail(), "wrong-password").andExpect(status().isUnauthorized());
        }
        login(user.getEmail(), PASSWORD).andExpect(status().isOk());

        // Counter was reset, so 4 more failures still do not lock the account
        for (int i = 0; i < SuperConstant.LOGIN_MAX_FAILURES - 1; i++) {
            login(user.getEmail(), "wrong-password").andExpect(status().isUnauthorized());
        }
        login(user.getEmail(), PASSWORD).andExpect(status().isOk());
    }

    @Test
    @DisplayName("unknown emails get the same 401 and are locked out the same way (no user enumeration)")
    void unknownEmail_sameResponseAndLockout() throws Exception {
        String email = "ghost_" + UUID.randomUUID().toString().substring(0, 8) + "@bankx.com";

        for (int i = 0; i < SuperConstant.LOGIN_MAX_FAILURES; i++) {
            login(email, "whatever").andExpect(status().isUnauthorized());
        }
        login(email, "whatever").andExpect(status().isTooManyRequests());
    }

    @Test
    @DisplayName("money movement: 10 requests per user per minute, the 11th gets 429 + Retry-After")
    void moneyMovement_limitedPerUser() throws Exception {
        User owner = createUser(PASSWORD);
        Account account = createAccount(owner);
        CustomUserDetails principal = new CustomUserDetails(owner.getId(), owner.getEmail(), null, true,
                List.of(new SimpleGrantedAuthority("TRANSACTION:CREATE")));

        for (int i = 0; i < 10; i++) {
            deposit(principal, account).andExpect(status().isCreated());
        }
        deposit(principal, account)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // Another user has an independent bucket
        User other = createUser(PASSWORD);
        Account otherAccount = createAccount(other);
        CustomUserDetails otherPrincipal = new CustomUserDetails(other.getId(), other.getEmail(), null, true,
                List.of(new SimpleGrantedAuthority("TRANSACTION:CREATE")));
        deposit(otherPrincipal, otherAccount).andExpect(status().isCreated());
    }

    // ─── helpers ────────────────────────────────────────────

    private ResultActions login(String email, String password) throws Exception {
        String body = "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
        return mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions deposit(CustomUserDetails principal, Account to) throws Exception {
        String body = "{\"toAccountId\":\"" + to.getId() + "\",\"amount\":1.00,\"currency\":\"USD\","
                + "\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}";
        return mockMvc.perform(post("/api/v1/me/transactions/deposit")
                .with(user(principal))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private User createUser(String rawPassword) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("rl_" + suffix);
        user.setEmail("rl_" + suffix + "@bankx.com");
        user.setPasswordHash(passwordEncoder.encode(rawPassword));
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        return userRepository.save(user);
    }

    private Account createAccount(User owner) {
        Account account = new Account();
        account.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        account.setAccountType(AccountType.CHECKING);
        account.setBalance(new BigDecimal("1000.00"));
        account.setCurrency(CurrencyEnum.USD);
        account.setStatus(AccountStatus.ACTIVE);
        account.setUser(owner);
        return accountRepository.save(account);
    }
}
