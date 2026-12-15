package com.ssuai.domain.auth.saint;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration for {@link SaintSessionStore}.
 *
 * <p>{@code encryptionKey} reads the shared
 * {@code SSUAI_CREDENTIAL_ENCRYPTION_KEY} env var
 * ({@code docs/security.md} §3). Empty default → {@code SaintSessionStore}
 * generates an ephemeral random key per JVM start (dev/test convenience —
 * any stored cookies become unreadable after restart, forcing the user
 * to re-do SSO). Prod must set the env var; otherwise rotating the JVM
 * silently invalidates everyone's saved session.
 *
 * <p>{@code ttl} caps how long the post-SSO portal cookies live in the
 * store. 30 minutes is the spec default ({@code docs/tasks/16-...} §1).
 * Shorter than the worst-case upstream cookie lifetime, so the store
 * never holds something the upstream already rejected.
 *
 * <p>{@code maxSessions} bounds the LRU map so a flood of SSO callbacks
 * cannot exhaust heap; eldest-accessed entry evicts when the cap is hit.
 */
@Component
@ConfigurationProperties(prefix = "ssuai.saint.session")
public class SaintSessionProperties {

    private Duration ttl = Duration.ofMinutes(30);
    private int maxSessions = 1000;
    private String encryptionKey = "";
    /**
     * u-SAINT calls in flight, all users together. One call takes 10 to 50 seconds and holds a request
     * thread, so without a bound a burst of sign-ins takes all 200 threads and the public pages stop
     * answering too. Until 2026-12 the ten-connection DB pool bounded this by accident (ADR 0110);
     * 24 is a deliberate, modest step up for one vCPU and one outbound address. Not load-tested.
     */
    private int maxConcurrentCalls = 24;
    /** Longest a call waits for a place before it is refused as rate-limited. */
    private Duration callWait = Duration.ofSeconds(10);
    /**
     * u-SAINT calls in flight or waiting, all users together. Each one holds a request thread: the
     * signed-in first page sends five, and they wait for each other. Without this bound forty
     * students loading at once take all 200 threads and the public pages stop answering. Past it
     * a call is refused at once as rate-limited.
     */
    private int maxPendingCalls = 100;

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    public int getMaxConcurrentCalls() {
        return maxConcurrentCalls;
    }

    public void setMaxConcurrentCalls(int maxConcurrentCalls) {
        this.maxConcurrentCalls = maxConcurrentCalls;
    }

    public int getMaxPendingCalls() {
        return maxPendingCalls;
    }

    public void setMaxPendingCalls(int maxPendingCalls) {
        this.maxPendingCalls = maxPendingCalls;
    }

    public Duration getCallWait() {
        return callWait;
    }

    public void setCallWait(Duration callWait) {
        this.callWait = callWait;
    }

    public String getEncryptionKey() {
        return encryptionKey;
    }

    public void setEncryptionKey(String encryptionKey) {
        this.encryptionKey = encryptionKey;
    }
}
