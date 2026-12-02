package com.ssuai.domain.lms.connector;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import com.ssuai.global.exception.ConnectorRateLimitedException;

/**
 * Politeness toward the school's LMS (ADR 0105): every request to canvas/commons takes a token from
 * the caller's bucket and from one shared bucket. An interactive request waits at most
 * {@code maxWait} for tokens; beyond that it fails with a retryable rate-limit outcome instead of
 * queueing without bound. Background work ({@link #background}, the export builder) does not touch
 * the users' buckets, takes shared tokens only while {@code backgroundReserve} stay free for
 * interactive calls, and waits patiently ({@code backgroundMaxWait}). Single instance (ADR 0101), so
 * in-memory buckets are the whole picture.
 */
@Component
@ConfigurationProperties(prefix = "ssuai.lms.upstream")
public class LmsUpstreamLimiter {

    /** Requests one user may burst (a cold course listing with size checks is ~45). */
    private int perUserBurst = 60;
    /** Sustained requests per second for one user. */
    private double perUserPerSecond = 1.0;
    /** Requests all users together may burst: about two cold course listings at once. */
    private int globalBurst = 120;
    /** Sustained requests per second toward the school for all users and background work together. */
    private double globalPerSecond = 12.0;
    /** Shared tokens background work leaves for interactive calls. */
    private int backgroundReserve = 60;
    /** Longest an interactive request waits for tokens before failing. */
    private Duration maxWait = Duration.ofSeconds(3);
    /** Longest one background request waits for tokens before failing. */
    private Duration backgroundMaxWait = Duration.ofMinutes(2);

    private static final ThreadLocal<Boolean> BACKGROUND = ThreadLocal.withInitial(() -> false);
    /** Users whose buckets are remembered (LRU). */
    private int maxUsers = 5_000;

    private final Map<String, Bucket> users = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
            return size() > maxUsers;
        }
    };
    private Bucket global;

    /** No limits; for isolated connector tests and tools that build connectors by hand. */
    public static LmsUpstreamLimiter unlimited() {
        LmsUpstreamLimiter limiter = new LmsUpstreamLimiter();
        limiter.perUserBurst = Integer.MAX_VALUE;
        limiter.globalBurst = Integer.MAX_VALUE;
        return limiter;
    }

    /** Runs {@code work} on this thread as background LMS traffic (see the class comment). */
    public static <T> T background(Supplier<T> work) {
        boolean outer = BACKGROUND.get();
        BACKGROUND.set(true);
        try {
            return work.get();
        } finally {
            BACKGROUND.set(outer);
        }
    }

    /** Takes one request token for {@code owner} (may be null for unowned calls) and one global token. */
    public void acquire(String owner) {
        Bucket shared;
        synchronized (this) {
            if (global == null) {
                global = new Bucket(globalBurst, globalPerSecond);
            }
            shared = global;
        }
        if (BACKGROUND.get()) {
            shared.take(System.nanoTime() + backgroundMaxWait.toNanos(), Math.min(backgroundReserve, globalBurst - 1));
            return;
        }
        long deadline = System.nanoTime() + maxWait.toNanos();
        Bucket bucket = null;
        if (owner != null && !owner.isBlank()) {
            synchronized (users) {
                bucket = users.computeIfAbsent(owner, ignored -> new Bucket(perUserBurst, perUserPerSecond));
            }
            bucket.take(deadline, 0);
        }
        try {
            shared.take(deadline, 0);
        } catch (LmsUpstreamThrottledException refused) {
            if (bucket != null) {
                bucket.refund(); // the request was not sent, so it does not count against the user
            }
            throw refused;
        }
    }

    private final class Bucket {
        private final double capacity;
        private final double perNano;
        private double tokens;
        private long refilledAt = System.nanoTime();

        Bucket(int capacity, double perSecond) {
            this.capacity = capacity;
            this.perNano = perSecond / 1_000_000_000d;
            this.tokens = capacity;
        }

        /** Takes a token, leaving at least {@code reserve} for others, waiting until {@code deadline}. */
        void take(long deadline, int reserve) {
            while (true) {
                long wait;
                synchronized (this) {
                    long now = System.nanoTime();
                    tokens = Math.min(capacity, tokens + (now - refilledAt) * perNano);
                    refilledAt = now;
                    if (tokens >= 1 + reserve) {
                        tokens -= 1;
                        return;
                    }
                    wait = (long) Math.ceil((1 + reserve - tokens) / perNano);
                    if (now + wait > deadline) {
                        throw new LmsUpstreamThrottledException(Duration.ofNanos(wait));
                    }
                }
                try {
                    Thread.sleep(Duration.ofNanos(wait));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new LmsUpstreamThrottledException(Duration.ofNanos(wait));
                }
            }
        }

        synchronized void refund() {
            tokens = Math.min(capacity, tokens + 1);
        }

        synchronized double available() {
            return tokens;
        }
    }

    /** Package-visible for tests: the tokens {@code owner} has left (full bucket if unknown). */
    double tokens(String owner) {
        synchronized (users) {
            Bucket bucket = users.get(owner);
            return bucket == null ? perUserBurst : bucket.available();
        }
    }

    /** Our own limit was reached (not the LMS answering 429); the caller can retry shortly. */
    public static final class LmsUpstreamThrottledException extends ConnectorRateLimitedException {
        LmsUpstreamThrottledException(Duration retryAfter) {
            super(retryAfter.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : retryAfter, null);
        }
    }

    public int getBackgroundReserve() {
        return backgroundReserve;
    }

    public void setBackgroundReserve(int backgroundReserve) {
        this.backgroundReserve = backgroundReserve;
    }

    public Duration getBackgroundMaxWait() {
        return backgroundMaxWait;
    }

    public void setBackgroundMaxWait(Duration backgroundMaxWait) {
        this.backgroundMaxWait = backgroundMaxWait;
    }

    public int getPerUserBurst() {
        return perUserBurst;
    }

    public void setPerUserBurst(int perUserBurst) {
        this.perUserBurst = perUserBurst;
    }

    public double getPerUserPerSecond() {
        return perUserPerSecond;
    }

    public void setPerUserPerSecond(double perUserPerSecond) {
        this.perUserPerSecond = perUserPerSecond;
    }

    public int getGlobalBurst() {
        return globalBurst;
    }

    public void setGlobalBurst(int globalBurst) {
        this.globalBurst = globalBurst;
    }

    public double getGlobalPerSecond() {
        return globalPerSecond;
    }

    public void setGlobalPerSecond(double globalPerSecond) {
        this.globalPerSecond = globalPerSecond;
    }

    public Duration getMaxWait() {
        return maxWait;
    }

    public void setMaxWait(Duration maxWait) {
        this.maxWait = maxWait;
    }

    public int getMaxUsers() {
        return maxUsers;
    }

    public void setMaxUsers(int maxUsers) {
        this.maxUsers = maxUsers;
    }
}
