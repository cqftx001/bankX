package com.bankx.demo.benchmark;

import com.bankx.demo.account.entity.Account;
import com.bankx.demo.account.repository.AccountRepository;
import com.bankx.demo.common.enums.AccountStatus;
import com.bankx.demo.common.enums.AccountType;
import com.bankx.demo.common.enums.CurrencyEnum;
import com.bankx.demo.common.enums.UserStatus;
import com.bankx.demo.common.exception.BaseException;
import com.bankx.demo.transaction.dto.WithDrawRequest;
import com.bankx.demo.transaction.service.TransactionService;
import com.bankx.demo.transaction.service.impl.TransactionServiceImpl;
import com.bankx.demo.user.entity.User;
import com.bankx.demo.user.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.retry.RetryCallback;
import org.springframework.retry.RetryContext;
import org.springframework.retry.RetryListener;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reproducible hot-account benchmark: N threads withdraw from ONE account at the same instant.
 * Compares
 *   A) optimistic locking only   (TransactionServiceImpl: @Version + @Retryable x3)
 *   B) account lock + optimistic (TransactionService @Primary: Redisson lock wraps A)
 *
 * Skipped by default. Run it yourself and quote YOUR numbers:
 *
 *   mvn test -Dtest=HotAccountContentionBenchmark -Dbenchmark=true \
 *            -Dbench.threads=100 -Dbench.rounds=5
 *
 * Against Postgres instead of H2 (closer to production), add:
 *   -Dspring.datasource.url=jdbc:postgresql://localhost:5432/bankx_bench
 *   -Dspring.datasource.username=... -Dspring.datasource.password=...
 *   -Dspring.datasource.driver-class-name=org.postgresql.Driver
 *   -Dspring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect
 *
 * Retry rate: a RetryListener bean (picked up by @Retryable as a global listener) counts
 * how many attempts of each request failed and were retried by Spring Retry.
 *
 * Results are printed and written to target/benchmark/hot-account-<timestamp>.md.
 * Every round also checks the money invariant: final balance == initial - successes.
 *
 * 中文：可复现的热点账户压测。默认跳过，加 -Dbenchmark=true 才运行。
 * 面试引用的数字必须是你自己机器上跑出来的，并说明环境和局限性。
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfSystemProperty(named = "benchmark", matches = "true")
@DisplayName("Benchmark: hot account contention")
class HotAccountContentionBenchmark {

    private static final BigDecimal AMOUNT = new BigDecimal("1.00");

    private final int threads = Integer.getInteger("bench.threads", 100);
    private final int rounds = Integer.getInteger("bench.rounds", 5);

    @Autowired private TransactionServiceImpl optimisticOnly;   // A
    @Autowired private TransactionService lockedService;       // B (@Primary decorator)
    @Autowired private UserRepository userRepository;
    @Autowired private AccountRepository accountRepository;

    /** Failed attempts of the current request (Spring Retry re-runs on the same thread). */
    private static final ThreadLocal<int[]> FAILED_ATTEMPTS = ThreadLocal.withInitial(() -> new int[1]);

    @TestConfiguration
    static class RetryCounterConfig {
        @Bean
        RetryListener benchmarkRetryCounter() {
            return new RetryListener() {
                @Override
                public <T, E extends Throwable> void onError(RetryContext ctx, RetryCallback<T, E> cb, Throwable t) {
                    FAILED_ATTEMPTS.get()[0]++;
                }
            };
        }
    }

    @Test
    void compare() throws Exception {
        Map<String, TransactionService> modes = new LinkedHashMap<>();
        modes.put("A. optimistic only", optimisticOnly);
        modes.put("B. lock + optimistic", lockedService);

        // Warm-up (JIT, connection pools, Redis connection); not recorded
        for (TransactionService s : modes.values()) runRound(s, Math.min(threads, 20));

        Map<String, List<RoundResult>> results = new LinkedHashMap<>();
        for (int r = 0; r < rounds; r++) {
            for (Map.Entry<String, TransactionService> e : modes.entrySet()) {
                results.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(runRound(e.getValue(), threads));
            }
        }

        String report = report(results);
        System.out.println(report);
        Path out = Path.of("target", "benchmark",
                "hot-account-" + LocalDateTime.now().toString().replace(':', '-') + ".md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report);
        System.out.println("Report written to " + out.toAbsolutePath());
    }

    private RoundResult runRound(TransactionService service, int n) throws Exception {
        User user = createUser();
        BigDecimal initial = AMOUNT.multiply(BigDecimal.valueOf(n * 2L));
        Account account = createAccount(user, initial);

        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Outcome>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                FAILED_ATTEMPTS.get()[0] = 0;
                long t0 = System.nanoTime();
                String kind;
                try {
                    service.withdraw(user.getId(), withdraw(account));
                    kind = "success";
                } catch (ObjectOptimisticLockingFailureException e) {
                    kind = "optimistic-conflict";
                } catch (BaseException e) {
                    kind = e.getErrorCode().name();
                } catch (RuntimeException e) {
                    kind = e.getClass().getSimpleName();
                }
                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                int failedAttempts = FAILED_ATTEMPTS.get()[0];
                // A successful request retried once per failed attempt; a failed one gave up after its last attempt
                int retries = kind.equals("success") ? failedAttempts : Math.max(0, failedAttempts - 1);
                return new Outcome(kind, ms, retries);
            }));
        }
        ready.await();
        long wall0 = System.nanoTime();
        start.countDown();
        List<Outcome> outcomes = new ArrayList<>();
        for (Future<Outcome> f : futures) outcomes.add(f.get(120, TimeUnit.SECONDS));
        double wallMs = (System.nanoTime() - wall0) / 1_000_000.0;
        pool.shutdown();

        long successes = outcomes.stream().filter(o -> o.kind.equals("success")).count();
        BigDecimal finalBalance = accountRepository.findById(account.getId()).orElseThrow().getBalance();
        // Money invariant: no lost update, no double debit, in either mode
        assertThat(finalBalance).isEqualByComparingTo(initial.subtract(AMOUNT.multiply(BigDecimal.valueOf(successes))));

        return new RoundResult(outcomes, wallMs);
    }

    // ─── reporting ──────────────────────────────────────────

    private String report(Map<String, List<RoundResult>> results) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Hot account benchmark\n\n");
        sb.append("- Threads per round: ").append(threads).append(", rounds: ").append(rounds).append('\n');
        sb.append("- Each thread: one withdraw of ").append(AMOUNT).append(" from the same account, unique idempotency key\n");
        sb.append("- Datasource: ").append(System.getProperty("spring.datasource.url", "H2 in-memory (test profile)")).append('\n');
        sb.append("- JVM: ").append(System.getProperty("java.version"))
          .append(", CPUs: ").append(Runtime.getRuntime().availableProcessors())
          .append(", OS: ").append(System.getProperty("os.name")).append("\n\n");
        sb.append("| Mode | Success rate (avg) | Success rate (min) | P50 ms | P99 ms | Max ms | Throughput ops/s | Retried requests | Retries / request | Failures |\n");
        sb.append("|---|---|---|---|---|---|---|---|---|---|\n");
        for (Map.Entry<String, List<RoundResult>> e : results.entrySet()) {
            List<RoundResult> rs = e.getValue();
            List<Double> successLatencies = new ArrayList<>();
            Map<String, Integer> failures = new LinkedHashMap<>();
            double rateSum = 0, rateMin = 100, opsSum = 0;
            long requests = 0, retriedRequests = 0, retries = 0;
            for (RoundResult r : rs) {
                long ok = r.outcomes.stream().filter(o -> o.kind.equals("success")).count();
                double rate = 100.0 * ok / r.outcomes.size();
                rateSum += rate;
                rateMin = Math.min(rateMin, rate);
                opsSum += ok / (r.wallMs / 1000.0);
                for (Outcome o : r.outcomes) {
                    requests++;
                    retries += o.retries;
                    if (o.retries > 0) retriedRequests++;
                    if (o.kind.equals("success")) successLatencies.add(o.ms);
                    else failures.merge(o.kind, 1, Integer::sum);
                }
            }
            Collections.sort(successLatencies);
            sb.append("| ").append(e.getKey())
              .append(" | ").append(String.format("%.1f%%", rateSum / rs.size()))
              .append(" | ").append(String.format("%.1f%%", rateMin))
              .append(" | ").append(fmt(percentile(successLatencies, 50)))
              .append(" | ").append(fmt(percentile(successLatencies, 99)))
              .append(" | ").append(fmt(percentile(successLatencies, 100)))
              .append(" | ").append(String.format("%.0f", opsSum / rs.size()))
              .append(" | ").append(String.format("%.1f%%", 100.0 * retriedRequests / requests))
              .append(" | ").append(String.format("%.2f", (double) retries / requests))
              .append(" | ").append(failures.isEmpty() ? "none" : failures.toString())
              .append(" |\n");
        }
        sb.append("\nLatency percentiles are over successful requests only, across all rounds.\n");
        sb.append("Throughput = successful withdrawals / wall time of the round, averaged over rounds.\n");
        sb.append("Retried requests = share of requests that hit at least one @Retryable retry (max 3 attempts).\n");
        return sb.toString();
    }

    private static double percentile(List<Double> sorted, int p) {
        if (sorted.isEmpty()) return Double.NaN;
        int idx = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    private static String fmt(double v) {
        return Double.isNaN(v) ? "-" : String.format("%.1f", v);
    }

    private record Outcome(String kind, double ms, int retries) {}

    private record RoundResult(List<Outcome> outcomes, double wallMs) {}

    // ─── fixtures ───────────────────────────────────────────

    private WithDrawRequest withdraw(Account from) {
        WithDrawRequest req = new WithDrawRequest();
        req.setFromAccountId(from.getId());
        req.setAmount(AMOUNT);
        req.setCurrency(CurrencyEnum.USD);
        req.setIdempotencyKey(UUID.randomUUID().toString());
        return req;
    }

    private User createUser() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        User user = new User();
        user.setUsername("bench_" + suffix);
        user.setEmail("bench_" + suffix + "@bankx.com");
        user.setPasswordHash("not-used");
        user.setPhone("5550000000");
        user.setStatus(UserStatus.ACTIVE);
        return userRepository.save(user);
    }

    private Account createAccount(User owner, BigDecimal balance) {
        Account account = new Account();
        account.setAccountNumber(String.format("%016d", ThreadLocalRandom.current().nextLong(1L, 10_000_000_000_000_000L)));
        account.setAccountType(AccountType.CHECKING);
        account.setBalance(balance);
        account.setCurrency(CurrencyEnum.USD);
        account.setStatus(AccountStatus.ACTIVE);
        account.setUser(owner);
        return accountRepository.save(account);
    }
}
