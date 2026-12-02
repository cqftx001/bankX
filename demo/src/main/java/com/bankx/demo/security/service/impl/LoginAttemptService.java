package com.bankx.demo.security.service.impl;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.exception.RateLimitExceededException;
import com.bankx.demo.common.ratelimit.SlidingWindowRateLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Locale;

/**
 * Brute-force protection for login: at most {@link SuperConstant#LOGIN_MAX_FAILURES} failed
 * attempts per email in a rolling {@link SuperConstant#LOGIN_FAILURE_WINDOW_MS} window.
 *
 * Only failures are counted, so a legitimate user who logs in successfully is never throttled,
 * and a success clears the counter. The key is the email whether or not the account exists,
 * so the lockout response does not reveal which emails are registered.
 *
 * 中文：登录防暴力破解。只统计失败次数，成功即清零；不存在的邮箱同样计数，避免用户枚举。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LoginAttemptService {

    private final SlidingWindowRateLimiter rateLimiter;

    /** Throws 429 if this email is currently locked out. */
    public void checkNotLocked(String email) {
        long waitMs = rateLimiter.peek(key(email),
                SuperConstant.LOGIN_MAX_FAILURES, SuperConstant.LOGIN_FAILURE_WINDOW_MS);
        if (waitMs > 0) {
            throw new RateLimitExceededException(
                    "Too many failed login attempts, please try again later", waitMs);
        }
    }

    public void recordFailure(String email) {
        long waitMs = rateLimiter.record(key(email),
                SuperConstant.LOGIN_MAX_FAILURES, SuperConstant.LOGIN_FAILURE_WINDOW_MS);
        if (waitMs > 0) {
            log.warn("Login locked after repeated failures, lockedForMs={}", waitMs);
        }
    }

    public void recordSuccess(String email) {
        rateLimiter.reset(key(email));
    }

    private String key(String email) {
        return SuperConstant.REDIS_LOGIN_FAIL_PREFIX + email.trim().toLowerCase(Locale.ROOT);
    }
}
