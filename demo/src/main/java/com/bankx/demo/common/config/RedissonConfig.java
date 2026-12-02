package com.bankx.demo.common.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Redisson client used for distributed locks.
 *
 * Built by hand from spring.data.redis.* instead of using redisson-spring-boot-starter,
 * so the lock library does not depend on Spring Boot version compatibility.
 *
 * 中文：手动构建 RedissonClient，复用 spring.data.redis 配置，避免 starter 与 Spring Boot 4 的兼容问题。
 */
@Configuration
public class RedissonConfig {

    @Value("${spring.data.redis.host:localhost}")
    private String host;

    @Value("${spring.data.redis.port:6379}")
    private int port;

    @Value("${spring.data.redis.password:}")
    private String password;

    /** Watchdog lease: lock auto-renews every leaseTimeout / 3 while the holder is alive. */
    @Value("${bankx.lock.watchdog-timeout-ms:30000}")
    private long watchdogTimeoutMs;

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient() {
        Config config = new Config();
        config.setLockWatchdogTimeout(watchdogTimeoutMs);
        // Connect on first use, so the app still starts when Redis is down (locks then fail open).
        config.setLazyInitialization(true);

        SingleServerConfig server = config.useSingleServer()
                .setAddress("redis://" + host + ":" + port);
        if (StringUtils.hasText(password)) {
            server.setPassword(password);
        }
        return Redisson.create(config);
    }
}
