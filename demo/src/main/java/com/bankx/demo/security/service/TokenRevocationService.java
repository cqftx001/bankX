package com.bankx.demo.security.service;

import com.bankx.demo.common.constant.SuperConstant;
import com.bankx.demo.security.properties.JwtProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Date;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Revokes every JWT of a user at once, without tracking individual tokens.
 *
 * JWTs are stateless, so freezing a user or changing their role does nothing to a token
 * they already hold: the old roles stay inside its claims until it expires. Instead we store
 * one timestamp per user, auth:revoked-before:{userId}, and the JWT filter rejects any token
 * whose issued-at is earlier. The key only needs to live as long as the longest token (JWT TTL).
 *
 * 中文：按用户整体吊销 token。存一个"此时间之前签发的 token 全部作废"的时间戳，
 * 过滤器比对 token 的 iat。冻结用户、修改角色后立即生效，无需逐个拉黑 token。
 */
@Service
@RequiredArgsConstructor
public class TokenRevocationService {

    private final StringRedisTemplate redisTemplate;
    private final JwtProperties jwtProperties;

    public void revokeAllTokens(UUID userId) {
        redisTemplate.opsForValue().set(
                key(userId),
                String.valueOf(System.currentTimeMillis()),
                jwtProperties.getTtl(),
                TimeUnit.MILLISECONDS);
        // Login state kept by AuthServiceImpl
        redisTemplate.delete(SuperConstant.REDIS_TOKEN_PREFIX + userId);
    }

    /**
     * JWT iat has second precision, so the revocation time is rounded UP to the next second.
     * A token issued in the same second as the revocation is rejected (the user just logs in
     * again a moment later) rather than letting a pre-revocation token slip through.
     */
    public boolean isRevoked(UUID userId, Date issuedAt) {
        String revokedAt = redisTemplate.opsForValue().get(key(userId));
        if (revokedAt == null || issuedAt == null) {
            return false;
        }
        long revokedAtSecond = (Long.parseLong(revokedAt) + 999) / 1000;
        return issuedAt.getTime() / 1000 < revokedAtSecond;
    }

    private String key(UUID userId) {
        return SuperConstant.REDIS_TOKEN_REVOKED_BEFORE_PREFIX + userId;
    }
}
