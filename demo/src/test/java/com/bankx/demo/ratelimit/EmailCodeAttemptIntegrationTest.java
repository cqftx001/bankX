package com.bankx.demo.ratelimit;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.security.dto.RegisterRequest;
import com.bankx.demo.security.service.AuthService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Email code guessing is limited")
class EmailCodeAttemptIntegrationTest {

    @Autowired private AuthService authService;
    @Autowired private StringRedisTemplate redisTemplate;
    @MockitoBean private JavaMailSender mailSender;

    @Test
    @DisplayName("After 5 wrong codes even the right one is refused; a newly sent code works again")
    void codeIsUselessAfterFiveWrongGuesses() {
        String email = newEmail();
        String code = sendCode(email);
        for (int i = 0; i < SuperConstant.EMAIL_CODE_MAX_ATTEMPTS; i++) {
            assertThat(register(email, wrong(code))).isEqualTo(ErrorCode.WRONG_VERIFICATION_CODE);
        }
        assertThat(register(email, code)).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);

        redisTemplate.delete(SuperConstant.REDIS_EMAIL_LIMIT_PREFIX + email); // the 5 minute resend wait is over
        assertThat(register(email, sendCode(email))).isNull();
    }

    @Test
    @DisplayName("200 guesses fired at once still get only 5 comparisons")
    void parallelGuessesCannotExceedTheLimit() throws Exception {
        String email = newEmail();
        String code = sendCode(email);
        int guesses = 200;
        CountDownLatch start = new CountDownLatch(1);
        List<ErrorCode> results = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(50)) {
            List<Future<ErrorCode>> futures = new ArrayList<>();
            for (int i = 0; i < guesses; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return register(email, wrong(code));
                }));
            }
            start.countDown();
            for (Future<ErrorCode> f : futures) results.add(f.get(60, TimeUnit.SECONDS));
        }
        assertThat(results).filteredOn(ErrorCode.WRONG_VERIFICATION_CODE::equals)
                .hasSize(SuperConstant.EMAIL_CODE_MAX_ATTEMPTS);
        assertThat(results).filteredOn(ErrorCode.TOO_MANY_REQUESTS::equals)
                .hasSize(guesses - SuperConstant.EMAIL_CODE_MAX_ATTEMPTS);
    }

    private String sendCode(String email) {
        authService.sendVerificationCode(email);
        return redisTemplate.opsForValue().get(SuperConstant.REDIS_EMAIL_CODE_PREFIX + email);
    }

    /** The error code, or null when the registration went through. */
    private ErrorCode register(String email, String code) {
        RegisterRequest req = new RegisterRequest();
        req.setEmail(email);
        req.setCode(code);
        req.setUsername(email.substring(0, email.indexOf('@')));
        req.setPassword("Str0ngP@ss!");
        req.setFirstName("Test");
        req.setLastName("User");
        req.setPhone("5550000000");
        req.setDateOfBirth(java.time.LocalDate.of(2000, 1, 1));
        req.setAddressLine1("1 Test St");
        req.setCity("Testville");
        req.setState("CA");
        req.setZipCode("90001");
        req.setCountry("US");
        try {
            authService.register(req);
            return null;
        } catch (BaseException e) {
            return e.getErrorCode();
        }
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "000001" : "000000";
    }

    private static String newEmail() {
        return "code_" + UUID.randomUUID().toString().substring(0, 8) + "@bankx.com";
    }
}
