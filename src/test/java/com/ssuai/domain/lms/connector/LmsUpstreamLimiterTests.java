package com.ssuai.domain.lms.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.ssuai.global.exception.ConnectorRateLimitedException;

class LmsUpstreamLimiterTests {

    private static LmsUpstreamLimiter limiter(int userBurst, double userRate, int globalBurst, Duration maxWait) {
        LmsUpstreamLimiter limiter = new LmsUpstreamLimiter();
        limiter.setPerUserBurst(userBurst);
        limiter.setPerUserPerSecond(userRate);
        limiter.setGlobalBurst(globalBurst);
        limiter.setGlobalPerSecond(1000);
        limiter.setMaxWait(maxWait);
        return limiter;
    }

    @Test
    void burstIsServedThenTheCallerGetsARetryableOutcomeInsteadOfQueueing() {
        LmsUpstreamLimiter limiter = limiter(3, 0.1, 100, Duration.ofMillis(50));
        for (int i = 0; i < 3; i++) {
            limiter.acquire("owner-a");
        }
        long start = System.nanoTime();

        assertThatThrownBy(() -> limiter.acquire("owner-a"))
                .isInstanceOf(ConnectorRateLimitedException.class)
                .satisfies(thrown -> assertThat(((ConnectorRateLimitedException) thrown).getRetryAfter())
                        .isGreaterThanOrEqualTo(Duration.ofSeconds(1)));
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(500);
    }

    @Test
    void oneUsersBurstDoesNotSpendAnotherUsersBudget() {
        LmsUpstreamLimiter limiter = limiter(2, 0.1, 100, Duration.ZERO);
        limiter.acquire("owner-a");
        limiter.acquire("owner-a");

        limiter.acquire("owner-b");
        limiter.acquire("owner-b");
        assertThatThrownBy(() -> limiter.acquire("owner-a")).isInstanceOf(ConnectorRateLimitedException.class);
    }

    @Test
    void shortWaitsAreAbsorbed() {
        LmsUpstreamLimiter limiter = limiter(1, 20, 100, Duration.ofSeconds(1));
        limiter.acquire("owner-a");

        limiter.acquire("owner-a"); // refills in about 50 ms, within the wait budget
    }

    @Test
    void theSharedBucketBoundsAllUsersTogether() {
        LmsUpstreamLimiter limiter = limiter(100, 100, 2, Duration.ZERO);
        limiter.setGlobalPerSecond(0.1);
        limiter.acquire("a");
        limiter.acquire("b");

        assertThatThrownBy(() -> limiter.acquire("c")).isInstanceOf(ConnectorRateLimitedException.class);
    }

    @Test
    void aGlobalRefusalGivesTheUsersTokenBack() {
        LmsUpstreamLimiter limiter = limiter(60, 0.01, 1, Duration.ZERO);
        limiter.setGlobalPerSecond(0.01);
        limiter.acquire("other");
        for (int i = 0; i < 70; i++) {
            assertThatThrownBy(() -> limiter.acquire("victim")).isInstanceOf(ConnectorRateLimitedException.class);
        }

        assertThat(limiter.tokens("victim")).isGreaterThanOrEqualTo(60.0);
    }

    // The tests below run the production settings faster: every rate x factor, every wait / factor.
    private static LmsUpstreamLimiter scaled(int factor) {
        LmsUpstreamLimiter defaults = new LmsUpstreamLimiter();
        LmsUpstreamLimiter limiter = new LmsUpstreamLimiter();
        limiter.setPerUserBurst(defaults.getPerUserBurst());
        limiter.setPerUserPerSecond(defaults.getPerUserPerSecond() * factor);
        limiter.setGlobalBurst(defaults.getGlobalBurst());
        limiter.setGlobalPerSecond(defaults.getGlobalPerSecond() * factor);
        limiter.setBackgroundReserve(defaults.getBackgroundReserve());
        limiter.setMaxWait(defaults.getMaxWait().dividedBy(factor));
        limiter.setBackgroundMaxWait(defaults.getBackgroundMaxWait().dividedBy(factor));
        return limiter;
    }

    private static int refused(LmsUpstreamLimiter limiter, String owner, int requests) {
        int refused = 0;
        for (int i = 0; i < requests; i++) {
            try {
                limiter.acquire(owner);
            } catch (ConnectorRateLimitedException throttled) {
                refused++;
            }
        }
        return refused;
    }

    @Test
    void anExportRunsBesideTheSameUsersToolCallsWithoutRefusingEither() throws Exception {
        LmsUpstreamLimiter limiter = scaled(10);
        assertThat(refused(limiter, "student", 45)).isZero(); // prepare: cold listing with size checks
        AtomicInteger exportRefused = new AtomicInteger();
        Thread export = new Thread(() -> LmsUpstreamLimiter.background(() -> {
            exportRefused.addAndGet(refused(limiter, "student", 88)); // 44 files: resolve + download
            return null;
        }));
        export.start();
        int interactiveRefused = 0;
        int calls = 0;
        while (export.isAlive()) {
            interactiveRefused += refused(limiter, "student", 3); // one tool call every 3 s (0.3 s here)
            calls++;
            Thread.sleep(300);
        }
        export.join();

        assertThat(exportRefused.get()).isZero();
        assertThat(interactiveRefused).isZero();
        assertThat(calls).isPositive();
    }

    @Test
    void backgroundWorkLeavesTheReserveToInteractiveCalls() {
        LmsUpstreamLimiter limiter = new LmsUpstreamLimiter();
        limiter.setGlobalBurst(10);
        limiter.setGlobalPerSecond(0.01);
        limiter.setBackgroundReserve(4);
        limiter.setBackgroundMaxWait(Duration.ofMillis(50));
        int background = LmsUpstreamLimiter.background(() -> 10 - refused(limiter, null, 10));

        assertThat(background).isEqualTo(6);
        assertThat(refused(limiter, "student", 4)).isZero();
    }

    @Test
    void aRealisticEveningIsNotRefused() throws Exception {
        // 30 students start a session over ten minutes (one every 20 s, the first three at once);
        // each session is a cold listing with size checks (45 requests back to back) and then four
        // tool calls of 3 requests 10 s apart: 57 upstream requests, more than the 17 measured with
        // warm caches. No upstream latency, so requests arrive faster than they could in production.
        LmsUpstreamLimiter limiter = scaled(100);
        AtomicInteger refused = new AtomicInteger();
        List<Thread> students = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            String owner = "student-" + i;
            long startMs = i < 3 ? 0 : (i - 2) * 200L; // 20 s / 100
            Thread student = new Thread(() -> {
                try {
                    Thread.sleep(startMs);
                    refused.addAndGet(LmsUpstreamLimiterTests.refused(limiter, owner, 45));
                    for (int call = 0; call < 4; call++) {
                        Thread.sleep(100); // 10 s / 100
                        refused.addAndGet(LmsUpstreamLimiterTests.refused(limiter, owner, 3));
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            });
            students.add(student);
            student.start();
        }
        for (Thread student : students) {
            student.join();
        }

        assertThat(refused.get()).isZero();
    }
}
