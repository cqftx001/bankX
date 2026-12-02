package com.bankx.demo.audit;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.audit.entity.AuditLog;
import com.bankx.demo.audit.repository.AuditLogRepository;
import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.RoleEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.security.entity.UserRole;
import com.bankx.demo.security.repository.RoleRepository;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Audit trail end to end with real JWTs: successes and failures are both recorded,
 * failures survive the business rollback, secrets are never stored, and the log can be
 * queried and exported only with the right permission.
 * 中文：审计日志端到端测试。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("Audit log")
class AuditLogIntegrationTest {

    private static final String PASSWORD = "Str0ngP@ss!";

    @Autowired private MockMvc mockMvc;
    @Autowired private AuditLogRepository auditLogRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private AccountRepository accountRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private StringRedisTemplate redisTemplate;

    private User admin;
    private User customer;
    private String adminToken;
    private String customerToken;

    @BeforeEach
    void setUp() throws Exception {
        redisTemplate.delete(SuperConstant.REDIS_RATE_LIMIT_PREFIX + "login:ip:127.0.0.1");
        admin = createUser(RoleEnum.ROLE_ADMIN);
        customer = createUser(RoleEnum.ROLE_CUSTOMER);
        adminToken = token(admin.getEmail());
        customerToken = token(customer.getEmail());
    }

    @Test
    @DisplayName("a successful admin action is recorded with operator, resource and detail")
    void success_isRecorded() throws Exception {
        mockMvc.perform(patch("/api/v1/admin/users/{id}/freeze", customer.getId())
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"suspected fraud\"}"))
                .andExpect(status().isOk());

        AuditLog row = only("USER_FREEZE", customer.getId().toString());
        assertThat(row.isSuccess()).isTrue();
        assertThat(row.getOperatorId()).isEqualTo(admin.getId());
        assertThat(row.getOperatorEmail()).isEqualTo(admin.getEmail());
        assertThat(row.getDetail()).isEqualTo("suspected fraud");
        assertThat(row.getClientIp()).isEqualTo("127.0.0.1");
        assertThat(row.getRequestId()).isNotBlank();
    }

    @Test
    @DisplayName("a failed action is still recorded (with its error code) even though the business transaction rolled back")
    void failure_isRecorded() throws Exception {
        // Withdraw more than the balance -> INSUFFICIENT_FUNDS (2003), transaction rolls back
        Account account = createAccount(customer);
        mockMvc.perform(post("/api/v1/me/transactions/withdraw")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fromAccountId\":\"" + account.getId() + "\",\"amount\":500.00,\"currency\":\"USD\","
                                + "\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isBadRequest());

        List<AuditLog> rows = rows("WITHDRAW").stream()
                .filter(r -> customer.getId().equals(r.getOperatorId())).toList();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).isSuccess()).isFalse();
        assertThat(rows.get(0).getErrorCode()).isEqualTo("2003");
        assertThat(rows.get(0).getDetail()).contains("account=" + account.getId()).contains("amount=500");
    }

    @Test
    @DisplayName("a successful deposit is recorded with the new transaction id as resource id")
    void deposit_recordsTransactionId() throws Exception {
        Account account = createAccount(customer);
        String body = mockMvc.perform(post("/api/v1/me/transactions/deposit")
                        .header("Authorization", "Bearer " + customerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toAccountId\":\"" + account.getId() + "\",\"amount\":10.00,\"currency\":\"USD\","
                                + "\"idempotencyKey\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        String txId = JsonPath.read(body, "$.data.id");

        assertThat(only("DEPOSIT", txId).isSuccess()).isTrue();
    }

    @Test
    @DisplayName("login is audited by email and the password never appears anywhere in the row")
    void login_auditedWithoutPassword() throws Exception {
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + customer.getEmail() + "\",\"password\":\"wrong-" + PASSWORD + "\"}"))
                .andExpect(status().isUnauthorized());

        List<AuditLog> rows = rows("LOGIN").stream()
                .filter(r -> customer.getEmail().equals(r.getResourceId())).toList();
        assertThat(rows).extracting(AuditLog::isSuccess).contains(true, false);
        assertThat(rows).allSatisfy(r -> assertThat(String.valueOf(r.getDetail())).doesNotContain(PASSWORD));
    }

    @Test
    @DisplayName("admins can search and export; the export is itself audited; customers get 403")
    void searchAndExport() throws Exception {
        User target = createUser(RoleEnum.ROLE_CUSTOMER);
        mockMvc.perform(patch("/api/v1/admin/users/{id}/freeze", target.getId())
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"=HYPERLINK(\\\"http://evil\\\")\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/admin/audit-logs")
                        .param("action", "USER_FREEZE").param("resourceId", target.getId().toString())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].operatorId").value(admin.getId().toString()));

        String csv = mockMvc.perform(get("/api/v1/admin/audit-logs/export")
                        .param("action", "USER_FREEZE").param("resourceId", target.getId().toString())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andReturn().getResponse().getContentAsString();
        assertThat(csv).startsWith("occurred_at,operator_id");
        assertThat(csv).contains(target.getId().toString());
        // Formula injection neutralized: the cell starts with a quote, not '='
        assertThat(csv).contains("'=HYPERLINK").doesNotContain(",=HYPERLINK");

        assertThat(rows("AUDIT_LOG_EXPORT")).anySatisfy(r -> assertThat(r.getOperatorId()).isEqualTo(admin.getId()));

        mockMvc.perform(get("/api/v1/admin/audit-logs").header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden());
    }

    // ─── helpers ────────────────────────────────────────────

    private List<AuditLog> rows(String action) {
        return auditLogRepository.findAll().stream().filter(r -> r.getAction().equals(action)).toList();
    }

    private AuditLog only(String action, String resourceId) {
        List<AuditLog> rows = rows(action).stream().filter(r -> resourceId.equals(r.getResourceId())).toList();
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private String token(String email) throws Exception {
        String body = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.data.accessToken");
    }

    private User createUser(RoleEnum roleName) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("aud_" + suffix);
        user.setEmail("aud_" + suffix + "@bankx.com");
        user.setPasswordHash(passwordEncoder.encode(PASSWORD));
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        UserRole ur = new UserRole();
        ur.setUser(user);
        ur.setRole(roleRepository.findByName(roleName).orElseThrow());
        ur.setAssignedAt(LocalDateTime.now());
        user.getUserRoles().add(ur);
        return userRepository.save(user);
    }

    private Account createAccount(User owner) {
        Account a = new Account();
        a.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        a.setAccountType(AccountType.CHECKING);
        a.setBalance(new BigDecimal("100.00"));
        a.setCurrency(CurrencyEnum.USD);
        a.setStatus(AccountStatus.ACTIVE);
        a.setUser(owner);
        return accountRepository.save(a);
    }
}
