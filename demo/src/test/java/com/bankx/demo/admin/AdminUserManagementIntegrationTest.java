package com.bankx.demo.admin;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.RoleEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.security.entity.Role;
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
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end admin user management with real JWTs: freeze / unfreeze / assign role,
 * permission checks, and immediate session revocation.
 * 中文：用真实 JWT 走完整链路，验证冻结、解冻、分配角色和 token 即时失效。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("Admin user management")
class AdminUserManagementIntegrationTest {

    private static final String PASSWORD = "Str0ngP@ss!";

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private RoleRepository roleRepository;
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
        adminToken = loginToken(admin.getEmail());
        customerToken = loginToken(customer.getEmail());
    }

    @Test
    @DisplayName("freeze: old token is rejected immediately and login fails; unfreeze restores login")
    void freezeAndUnfreeze() throws Exception {
        myAccounts(customerToken).andExpect(status().isOk());

        freeze(customer.getId(), adminToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FROZEN"));

        // Token still has hours left, but the session was revoked server-side
        myAccounts(customerToken)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Session revoked, please login again"));
        // Frozen users cannot log in; same generic 401 as a wrong password
        login(customer.getEmail()).andExpect(status().isUnauthorized());

        unfreeze(customer.getId(), adminToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ACTIVE"));

        waitForNextSecond();
        String fresh = loginToken(customer.getEmail());
        myAccounts(fresh).andExpect(status().isOk());
        assertThat(userRepository.findById(customer.getId()).orElseThrow().getStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    @Test
    @DisplayName("assign role: old token (old permissions) is revoked, a new login carries the new role")
    void assignRole_revokesOldPermissions() throws Exception {
        assignRole(customer.getId(), "ROLE_TELLER", adminToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roles[0]").value("ROLE_TELLER"))
                .andExpect(jsonPath("$.data.roles.length()").value(1));

        myAccounts(customerToken).andExpect(status().isUnauthorized());

        waitForNextSecond();
        String body = login(customer.getEmail()).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String roles = JsonPath.read(body, "$.data.roles");
        assertThat(roles).contains("ROLE_TELLER").doesNotContain("ROLE_CUSTOMER");
    }

    @Test
    @DisplayName("customers cannot call admin endpoints (403)")
    void customer_forbidden() throws Exception {
        User other = createUser(RoleEnum.ROLE_CUSTOMER);
        freeze(other.getId(), customerToken).andExpect(status().isForbidden());
        assignRole(other.getId(), "ROLE_ADMIN", customerToken).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/users").header("Authorization", "Bearer " + customerToken))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("admins cannot freeze themselves or change their own role")
    void selfActions_rejected() throws Exception {
        freeze(admin.getId(), adminToken).andExpect(status().isBadRequest());
        assignRole(admin.getId(), "ROLE_CUSTOMER", adminToken).andExpect(status().isBadRequest());
        myAccounts(adminToken).andExpect(status().isOk());
    }

    @Test
    @DisplayName("invalid transitions and inputs are rejected")
    void invalidTransitions() throws Exception {
        unfreeze(customer.getId(), adminToken).andExpect(status().isBadRequest());          // not frozen
        freeze(customer.getId(), adminToken).andExpect(status().isOk());
        freeze(customer.getId(), adminToken).andExpect(status().isBadRequest());            // already frozen
        assignRole(customer.getId(), "ROLE_CUSTOMER", adminToken)
                .andExpect(status().isConflict());                                           // same single role
        freeze(UUID.randomUUID(), adminToken).andExpect(status().isNotFound());
        mockMvc.perform(patch("/api/v1/admin/users/{id}/freeze", customer.getId())
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"\"}"))
                .andExpect(status().isBadRequest());                                        // reason required
    }

    @Test
    @DisplayName("admins can list and fetch users")
    void listAndGet() throws Exception {
        mockMvc.perform(get("/api/v1/admin/users").param("size", "5")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isArray());
        mockMvc.perform(get("/api/v1/admin/users/{id}", customer.getId())
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.email").value(customer.getEmail()))
                .andExpect(jsonPath("$.data.roles[0]").value("ROLE_CUSTOMER"));
    }

    // ─── helpers ────────────────────────────────────────────

    private ResultActions freeze(UUID userId, String token) throws Exception {
        return mockMvc.perform(patch("/api/v1/admin/users/{id}/freeze", userId)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"test\"}"));
    }

    private ResultActions unfreeze(UUID userId, String token) throws Exception {
        return mockMvc.perform(patch("/api/v1/admin/users/{id}/unfreeze", userId)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reason\":\"test\"}"));
    }

    private ResultActions assignRole(UUID userId, String role, String token) throws Exception {
        return mockMvc.perform(patch("/api/v1/admin/users/{id}/role", userId)
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"role\":\"" + role + "\"}"));
    }

    private ResultActions myAccounts(String token) throws Exception {
        return mockMvc.perform(get("/api/v1/me/accounts").header("Authorization", "Bearer " + token));
    }

    private ResultActions login(String email) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"));
    }

    private String loginToken(String email) throws Exception {
        String body = login(email).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.data.accessToken");
    }

    /** JWT iat has second precision; a token from the revocation second is treated as revoked. */
    private static void waitForNextSecond() throws InterruptedException {
        Thread.sleep(1100);
    }

    private User createUser(RoleEnum roleName) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("adm_" + suffix);
        user.setEmail("adm_" + suffix + "@bankx.com");
        user.setPasswordHash(passwordEncoder.encode(PASSWORD));
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        Role role = roleRepository.findByName(roleName).orElseThrow();
        UserRole userRole = new UserRole();
        userRole.setUser(user);
        userRole.setRole(role);
        userRole.setAssignedAt(LocalDateTime.now());
        user.getUserRoles().add(userRole);
        return userRepository.save(user);
    }
}
