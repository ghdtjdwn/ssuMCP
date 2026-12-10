package com.ssuai.domain.auth.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Postgres-backed one-time state token store for the MCP auth login flow.
 *
 * <p>States survive pod restarts because they are stored in the {@code mcp_auth_states}
 * table (V6 migration). The previous in-memory implementation lost all pending states
 * on every deployment, causing spurious INVALID_STATE errors during the login flow.
 *
 * <p>Security properties:
 * <ul>
 *   <li>State is 128-bit random (UUID v4 hex, no hyphens).
 *   <li>Each state can be consumed exactly once — replay attempts return empty.
 *   <li>Expired states are rejected on consume.
 *   <li>The raw state is never logged; use the caller's session fingerprint instead.
 * </ul>
 */
@Component
public class McpAuthStateStore {

    private static final Logger log = LoggerFactory.getLogger(McpAuthStateStore.class);

    private final McpAuthStateRepository repository;
    private final McpAuthProperties properties;
    private final Clock clock;

    @Autowired
    public McpAuthStateStore(McpAuthStateRepository repository, McpAuthProperties properties) {
        this(repository, properties, Clock.systemUTC());
    }

    McpAuthStateStore(McpAuthStateRepository repository, McpAuthProperties properties, Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Generates a new one-time state token tied to the given session and provider,
     * persists it to Postgres, and returns the entry.
     */
    @Transactional
    public McpAuthStateEntry generate(McpAuthSessionId mcpSessionId, McpProviderType provider) {
        return generate(mcpSessionId, provider, 0L);
    }

    @Transactional
    public McpAuthStateEntry generate(
            McpAuthSessionId mcpSessionId,
            McpProviderType provider,
            long authRevision) {
        String state = UUID.randomUUID().toString().replace("-", "");
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.getStateTtl());
        repository.save(new McpAuthStateEntity(
                state, mcpSessionId.value(), provider.name(), expiresAt, now, authRevision));
        log.debug("mcp state generated session={} provider={}", mcpSessionId.fingerprint(), provider);
        return new McpAuthStateEntry(state, mcpSessionId, provider, expiresAt, authRevision);
    }

    /**
     * Looks up the state without consuming it. Returns the entry if it exists and has not expired.
     * Use this to validate state before performing side-effectful operations (e.g. credential check).
     */
    @Transactional(readOnly = true)
    public Optional<McpAuthStateEntry> peek(String state) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        return repository.findByStateAndExpiresAtAfter(state, clock.instant())
                .map(this::toEntry);
    }

    /**
     * Returns the login attempt already in progress for this session and provider, if its state
     * still has at least {@code minRemaining} left. Lets callers hand the same link out again
     * instead of starting a new attempt that would invalidate the one the user is completing.
     */
    @Transactional(readOnly = true)
    public Optional<McpAuthStateEntry> findPending(
            McpAuthSessionId sessionId, McpProviderType provider, Duration minRemaining) {
        if (sessionId == null || provider == null) {
            return Optional.empty();
        }
        return repository
                .findFirstBySessionIdAndProviderAndExpiresAtAfterOrderByExpiresAtDesc(
                        sessionId.value(), provider.name(), clock.instant().plus(minRemaining))
                .map(this::toEntry);
    }

    /**
     * Consumes the state token — atomically deletes it from the store and returns the entry
     * if it is present and not expired. Returns {@link Optional#empty()} if the state is
     * unknown, already consumed, or expired (replay and timeout protection).
     *
     * <p>The claim is made atomic via {@link McpAuthStateRepository#deleteIfActive}: the entry
     * is returned only when this caller's delete actually removed the row ({@code claimed == 1}).
     * If two concurrent callbacks present the same state, exactly one deletes the row and wins;
     * the loser sees {@code claimed == 0} and gets empty, even though its earlier {@code find}
     * had observed the (still-present) row. This closes the find-then-delete race.
     */
    @Transactional
    public Optional<McpAuthStateEntry> consume(String state) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        Optional<McpAuthStateEntity> found = repository.findByStateAndExpiresAtAfter(state, now);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        int claimed = repository.deleteIfActive(state, now);
        if (claimed != 1) {
            return Optional.empty();
        }
        remember(state, Use.IN_PROGRESS);
        return found.map(this::toEntry);
    }

    /** How the one callback that consumed a state ended. */
    public enum Use { IN_PROGRESS, LINKED, FAILED }

    private record ConsumedState(Use use, Instant until) {
    }

    // shortcut: in memory, so a repeat that reaches another instance or comes after a restart gets the
    // ordinary "expired" page; move this onto the mcp_auth_states row if the backend runs more than one instance.
    // Keyed by a hash of the state, never the state itself; guarded by itself.
    private final Map<String, ConsumedState> consumed = new LinkedHashMap<>();
    private static final int MAX_CONSUMED = 1_000;
    // Each waiter holds a servlet thread; past this many, a repeat gets "in progress" without waiting.
    static final int MAX_WAITERS = 8;
    private int waiters;

    /**
     * Records how the callback that consumed {@code state} ended. {@code linked=false} settles a use
     * still in progress as failed and never overrides a success. A state not consumed here is ignored.
     */
    public void finishUse(String state, boolean linked) {
        if (state == null) {
            return;
        }
        String key = key(state);
        synchronized (consumed) {
            ConsumedState current = consumed.get(key);
            if (current == null || current.use() == Use.LINKED) {
                return;
            }
            consumed.put(key, new ConsumedState(linked ? Use.LINKED : Use.FAILED, current.until()));
            consumed.notifyAll();
        }
    }

    /**
     * For a state that could not be consumed: how its earlier use here ended, waiting up to
     * {@code wait} while that use is still in progress (a browser that sent the callback twice).
     * Empty when the state was not consumed here within its TTL. Never consumes or links anything.
     */
    public Optional<Use> previousUse(String state, Duration wait) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        String key = key(state);
        long deadline = System.nanoTime() + wait.toNanos();
        synchronized (consumed) {
            boolean counted = false;
            try {
                while (true) {
                    prune();
                    ConsumedState current = consumed.get(key);
                    if (current == null) {
                        return Optional.empty();
                    }
                    long remaining = deadline - System.nanoTime();
                    if (current.use() != Use.IN_PROGRESS || remaining <= 0) {
                        return Optional.of(current.use());
                    }
                    if (!counted) {
                        if (waiters >= MAX_WAITERS) {
                            return Optional.of(Use.IN_PROGRESS);
                        }
                        waiters++;
                        counted = true;
                    }
                    try {
                        TimeUnit.NANOSECONDS.timedWait(consumed, remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return Optional.of(Use.IN_PROGRESS);
                    }
                }
            } finally {
                if (counted) {
                    waiters--;
                }
            }
        }
    }

    private void remember(String state, Use use) {
        synchronized (consumed) {
            prune();
            consumed.put(key(state), new ConsumedState(use, clock.instant().plus(properties.getStateTtl())));
            while (consumed.size() > MAX_CONSUMED) {
                consumed.remove(consumed.keySet().iterator().next());
            }
        }
    }

    /** Entries are in insertion order, so the expired ones are at the front. */
    private void prune() {
        Instant now = clock.instant();
        Iterator<ConsumedState> entries = consumed.values().iterator();
        while (entries.hasNext() && entries.next().until().isBefore(now)) {
            entries.remove();
        }
    }

    private static String key(String state) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    @Scheduled(fixedDelay = 3_600_000)
    @Transactional
    public void cleanupExpiredStates() {
        int deleted = repository.deleteByExpiresAtBefore(clock.instant());
        if (deleted > 0) {
            log.debug("mcp auth states expired count={}", deleted);
        }
    }

    int size() {
        return Math.toIntExact(repository.count());
    }

    @Transactional
    public void invalidateForSession(McpAuthSessionId sessionId) {
        if (sessionId != null) {
            repository.deleteBySessionId(sessionId.value());
        }
    }

    @Transactional
    public void invalidateForProvider(McpAuthSessionId sessionId, McpProviderType provider) {
        if (sessionId != null && provider != null) {
            repository.deleteBySessionIdAndProvider(sessionId.value(), provider.name());
        }
    }

    private McpAuthStateEntry toEntry(McpAuthStateEntity entity) {
        return new McpAuthStateEntry(
                entity.getState(),
                new McpAuthSessionId(entity.getSessionId()),
                McpProviderType.valueOf(entity.getProvider()),
                entity.getExpiresAt(),
                entity.getAuthRevision()
        );
    }
}
