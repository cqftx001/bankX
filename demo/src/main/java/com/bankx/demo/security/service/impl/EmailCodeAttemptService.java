package com.bankx.demo.security.service.impl;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.enums.ErrorCode;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.common.ratelimit.SlidingWindowRateLimiter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Stops guessing of 6-digit email codes: each code can be tried at most
 * {@link SuperConstant#EMAIL_CODE_MAX_ATTEMPTS} times, then a new one must be requested.
 *
 * The attempt is taken BEFORE the code is compared, in one atomic Redis script. Comparing first
 * and counting failures afterwards would let a burst of parallel guesses all get through.
 *
 * 中文：验证码防爆破。先原子占用一次机会再比对，并发猜测也不会超过上限。
 */
@Service
@RequiredArgsConstructor
public class EmailCodeAttemptService {

    private final SlidingWindowRateLimiter rateLimiter;

    /** Uses up one attempt for the code stored under this Redis key, or throws 429. */
    public void takeAttempt(String codeKey) {
        long waitMs = rateLimiter.tryAcquire(key(codeKey),
                SuperConstant.EMAIL_CODE_MAX_ATTEMPTS, SuperConstant.EMAIL_CODE_TTL * 1000);
        if (waitMs > 0) {
            throw new BaseException(ErrorCode.TOO_MANY_REQUESTS,
                    "Too many wrong codes, please request a new one");
        }
    }

    /** A new code was issued, or the code was used. */
    public void reset(String codeKey) {
        rateLimiter.reset(key(codeKey));
    }

    private String key(String codeKey) {
        return SuperConstant.REDIS_RATE_LIMIT_PREFIX + codeKey;
    }
}
