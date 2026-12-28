package com.ssuai.global.resilience;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Tunables for {@link PyxisResilience}'s dual rate cap
 * ({@code ssuai.resilience.pyxis.*}; see ADR 0080).
 *
 * <p>Two independent caps per operation type (read/write):
 * <ul>
 *   <li><b>Cluster cap</b> — the real "don't get our egress IP blocked by
 *       oasis.ssu.ac.kr" budget. Redis-shared (via Redisson {@code
 *       RRateLimiter}) so N replicas still total this many requests/second,
 *       not {@code limit × N}. Defaults keep ADR 0029's school-protection
 *       stance while sizing reads to the seat-scan fan-out: read 20/s, write
 *       2/s.</li>
 *   <li><b>Per-user fairness cap</b> — a tighter, per-principal budget so one
 *       heavy user cannot alone consume the entire cluster cap and starve
 *       everyone else. Defaults read 8/s, write 1/s. A seat "find any seat"
 *       request fans out to up to 6 room reads under one principal, so the
 *       per-user read budget must exceed the fan-out or a single legitimate
 *       request throttles itself (ADR 0097). Write's cluster budget
 *       is only 2/s total, so a per-user cap equal to it would let one user
 *       monopolize it; 1/s guarantees at least two users can get a write
 *       slot concurrently.</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "ssuai.resilience.pyxis")
public class PyxisResilienceProperties {

    private boolean redisEnabled = true;
    private int readClusterLimitPerSecond = 20;
    private Duration readTimeout = Duration.ofMillis(500);
    private int writeClusterLimitPerSecond = 2;
    /** Longer than the 1s write window, so the reserve that follows a swap's discharge waits instead of failing. */
    private Duration writeTimeout = Duration.ofMillis(1_200);
    private int perUserReadLimitPerSecond = 8;
    private int perUserWriteLimitPerSecond = 1;
    private long retryAfterCapMs = 2_000;

    public boolean isRedisEnabled() {
        return redisEnabled;
    }

    public void setRedisEnabled(boolean redisEnabled) {
        this.redisEnabled = redisEnabled;
    }

    public int getReadClusterLimitPerSecond() {
        return readClusterLimitPerSecond;
    }

    public void setReadClusterLimitPerSecond(int readClusterLimitPerSecond) {
        this.readClusterLimitPerSecond = requirePositive(readClusterLimitPerSecond, "readClusterLimitPerSecond");
    }

    public Duration getReadTimeout() {
        return readTimeout;
    }

    public void setReadTimeout(Duration readTimeout) {
        this.readTimeout = requireNonNegative(readTimeout, "readTimeout");
    }

    public int getWriteClusterLimitPerSecond() {
        return writeClusterLimitPerSecond;
    }

    public void setWriteClusterLimitPerSecond(int writeClusterLimitPerSecond) {
        this.writeClusterLimitPerSecond = requirePositive(writeClusterLimitPerSecond, "writeClusterLimitPerSecond");
    }

    public Duration getWriteTimeout() {
        return writeTimeout;
    }

    public void setWriteTimeout(Duration writeTimeout) {
        this.writeTimeout = requireNonNegative(writeTimeout, "writeTimeout");
    }

    public int getPerUserReadLimitPerSecond() {
        return perUserReadLimitPerSecond;
    }

    public void setPerUserReadLimitPerSecond(int perUserReadLimitPerSecond) {
        this.perUserReadLimitPerSecond = requirePositive(perUserReadLimitPerSecond, "perUserReadLimitPerSecond");
    }

    public int getPerUserWriteLimitPerSecond() {
        return perUserWriteLimitPerSecond;
    }

    public void setPerUserWriteLimitPerSecond(int perUserWriteLimitPerSecond) {
        this.perUserWriteLimitPerSecond = requirePositive(perUserWriteLimitPerSecond, "perUserWriteLimitPerSecond");
    }

    public long getRetryAfterCapMs() {
        return retryAfterCapMs;
    }

    public void setRetryAfterCapMs(long retryAfterCapMs) {
        this.retryAfterCapMs = requireNonNegative(retryAfterCapMs, "retryAfterCapMs");
    }

    private static int requirePositive(int value, String field) {
        if (value < 1) {
            throw new IllegalArgumentException(field + " must be >= 1");
        }
        return value;
    }

    private static Duration requireNonNegative(Duration value, String field) {
        if (value == null || value.isNegative()) {
            throw new IllegalArgumentException(field + " must be zero or positive");
        }
        return value;
    }

    private static long requireNonNegative(long value, String field) {
        if (value < 0) {
            throw new IllegalArgumentException(field + " must be zero or positive");
        }
        return value;
    }
}
