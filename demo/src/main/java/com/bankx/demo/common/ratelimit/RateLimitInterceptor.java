package com.bankx.demo.common.ratelimit;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.common.exception.RateLimitExceededException;
import com.bankx.demo.security.model.CustomUserDetails;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Enforces {@link RateLimit} on controller methods. Runs after the security filter chain,
 * so the authenticated user is already in the SecurityContext.
 *
 * Client IP is request.getRemoteAddr(). Behind a load balancer, set
 * server.forward-headers-strategy=framework so it reflects X-Forwarded-For from trusted
 * proxies only; reading the header directly would let clients spoof their IP.
 *
 * 中文：拦截器读取 @RateLimit 注解执行限流；按用户或按 IP 计数。
 */
@Component
@RequiredArgsConstructor
public class RateLimitInterceptor implements HandlerInterceptor {

    private final SlidingWindowRateLimiter rateLimiter;

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        RateLimit rateLimit = method.getMethodAnnotation(RateLimit.class);
        if (rateLimit == null) {
            return true;
        }

        String key = SuperConstant.REDIS_RATE_LIMIT_PREFIX + rateLimit.name() + ":" + subject(rateLimit, request);
        long waitMs = rateLimiter.tryAcquire(key, rateLimit.limit(), rateLimit.windowSeconds() * 1000);
        if (waitMs > 0) {
            throw new RateLimitExceededException("Too many requests, please slow down", waitMs);
        }
        return true;
    }

    private String subject(RateLimit rateLimit, HttpServletRequest request) {
        if (rateLimit.scope() == RateLimit.Scope.USER) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof CustomUserDetails user) {
                return "user:" + user.getUserId();
            }
        }
        return "ip:" + request.getRemoteAddr();
    }
}
