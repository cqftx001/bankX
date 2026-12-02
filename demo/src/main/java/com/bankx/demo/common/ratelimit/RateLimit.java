package com.bankx.demo.common.ratelimit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declarative sliding-window rate limit for a controller method.
 *
 * Example: {@code @RateLimit(name = "money-movement", scope = Scope.USER, limit = 10, windowSeconds = 60)}
 * allows each user 10 calls per rolling 60 seconds across every endpoint sharing that name.
 *
 * 中文：声明式限流注解。同名的接口共享一个窗口（例如存款/取款/转账共享 money-movement 额度）。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimit {

    /** Bucket name. Endpoints with the same name share one window. */
    String name();

    /** What to count per: the authenticated user, or the client IP. */
    Scope scope() default Scope.USER;

    int limit();

    long windowSeconds();

    enum Scope {
        /** Per authenticated user; falls back to IP when there is no user. */
        USER,
        /** Per client IP (use for anonymous endpoints such as login). */
        IP
    }
}
