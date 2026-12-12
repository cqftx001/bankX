package com.bankx.demo.common.constant;

public class SuperConstant {

    public static final String REQUEST_ID = "requestId";

    public static final String AUTHORIZATION_HEADER = "Authorization";

    public static final String TOKEN_TYPE = "Bearer";

    public static final String BEARER_PREFIX =  "Bearer ";

    // Redis Key prefix
    public static final String REDIS_BLACKLIST_PREFIX = "blacklist:";
    // Tokens of this user issued before the stored epoch-ms are rejected (freeze / role change)
    public static final String REDIS_TOKEN_REVOKED_BEFORE_PREFIX = "auth:revoked-before:";

    // Email 验证码
    public static final String REDIS_EMAIL_CODE_PREFIX = "email:code:";
    public static final String REDIS_EMAIL_LIMIT_PREFIX = "email:limit:";
    public static final String EMAIL_CHANGE_PREFIX = "email:change:";


    public static final long EMAIL_CODE_TTL = 30 * 60L;          // 验证码有效期30分钟
    public static final long EMAIL_LIMIT_TTL = 5 * 60L;         // 发送间隔限制300s
    public static final int EMAIL_CODE_MAX_ATTEMPTS = 5;        // 每个验证码最多尝试5次

    // Rate limiting (sliding window) / 限流
    public static final String REDIS_RATE_LIMIT_PREFIX = "ratelimit:";
    public static final String REDIS_LOGIN_FAIL_PREFIX = "ratelimit:login:fail:";
    public static final int LOGIN_MAX_FAILURES = 5;                    // 15 分钟内最多失败 5 次
    public static final long LOGIN_FAILURE_WINDOW_MS = 15 * 60 * 1000L;



}
