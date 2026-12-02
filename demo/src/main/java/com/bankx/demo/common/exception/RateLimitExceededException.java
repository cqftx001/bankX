package com.bankx.demo.common.exception;

import com.bankx.demo.common.enums.ErrorCode;
import lombok.Getter;

/**
 * Thrown when a rate limit is hit. Carries how long the client should wait,
 * which the handler returns as a Retry-After header.
 */
@Getter
public class RateLimitExceededException extends BaseException {

    private final long retryAfterSeconds;

    public RateLimitExceededException(String message, long retryAfterMs) {
        super(ErrorCode.TOO_MANY_REQUESTS, message);
        this.retryAfterSeconds = Math.max(1, (retryAfterMs + 999) / 1000);
    }
}
