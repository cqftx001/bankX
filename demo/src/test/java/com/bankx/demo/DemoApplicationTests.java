package com.bankx.demo;

import com.bankx.demo.security.properties.JwtProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Smoke test: the application context starts with the test profile (H2 + local Redis)
 * and JWT settings are bound. Does not print secrets.
 */
@SpringBootTest
@ActiveProfiles("test")
class DemoApplicationTests {

	@Autowired
	private JwtProperties jwtProperties;

	@Test
	void contextLoads() {
		assertThat(jwtProperties.getTtl()).isPositive();
	}
}
