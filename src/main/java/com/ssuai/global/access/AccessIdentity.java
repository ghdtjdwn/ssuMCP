package com.ssuai.global.access;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpSessionRepository;

/**
 * Pseudonymous refs for access events (ADR 0107).
 *
 * <p>{@code user} is ssuAgent's usage ref byte for byte: {@code u:} + the first 16 hex chars of
 * HMAC-SHA256(key, "usage-ref:v1:" + studentId), with the same shared secret, so one person is one
 * ref across chat and MCP and {@code python -m ssu_agent.usage whois} resolves both. Without the
 * key every user is {@code anon}; a raw student id is never returned.
 *
 * <p>MCP calls carry no student id, so the confirmed student id is stored on the MCP auth session
 * ({@code mcp_sessions.student_id}) when a login links it, and read back with a short cache. The id
 * goes only to the private access-event table; the shipped log line carries the ref.
 */
@Component
public class AccessIdentity {

    public static final String ANON = "anon";
    public static final String NO_SESSION = "none";

    private static final Logger log = LoggerFactory.getLogger(AccessIdentity.class);
    private static final String HMAC = "HmacSHA256";
    private static final long CACHE_MILLIS = 60_000;
    /** Longest a request thread waits for an uncached lookup; after that the event uses the stale value. */
    private static final long LOOKUP_WAIT_MILLIS = 200;
    private static final int CACHE_SIZE = 1024;

    private final byte[] key;
    private final byte[] sessionKey;
    private final McpSessionRepository sessions;
    private final Clock clock;
    // Lookups run here so a slow database or a full connection pool never holds a request longer than
    // LOOKUP_WAIT_MILLIS. Small bounded queue; when full the event uses what is cached.
    private final ExecutorService lookups = new ThreadPoolExecutor(1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), runnable -> {
                Thread thread = new Thread(runnable, "access-identity-lookup");
                thread.setDaemon(true);
                return thread;
            });
    private final Map<String, Cached> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    public AccessIdentity(
            @Value("${ssuai.access.hmac-key:}") String key,
            @Value("${ssuai.access.hmac-key-file:}") String keyFile,
            McpSessionRepository sessions,
            Clock clock) {
        String secret = key == null ? "" : key.strip();
        if (secret.isEmpty() && keyFile != null && !keyFile.isBlank()) {
            try {
                secret = Files.readString(Path.of(keyFile.strip()), StandardCharsets.UTF_8).strip();
            } catch (IOException exception) {
                log.warn("access hmac key file unreadable; user refs are anon: {}", exception.getClass().getSimpleName());
            }
        }
        this.key = secret.isEmpty() ? null : secret.getBytes(StandardCharsets.UTF_8);
        if (this.key == null) {
            log.warn("SSUAI_USAGE_HMAC_KEY is not set; access events carry user=anon");
        }
        // Session refs only group events; without the shared key a per-process key still groups them.
        this.sessionKey = this.key != null ? this.key : randomKey();
        this.sessions = sessions;
        this.clock = clock;
    }

    /** {@code u:<16 hex>} for a student id, or {@code anon}. */
    public String userRef(String studentId) {
        if (key == null || studentId == null || studentId.isBlank()) {
            return ANON;
        }
        return "u:" + hmac(key, "usage-ref:v1:" + studentId).substring(0, 16);
    }

    /** {@code s:<16 hex>} grouping ref for a session scope, or {@code none}. */
    public String sessionRef(String scope) {
        if (scope == null || scope.isBlank()) {
            return NO_SESSION;
        }
        return "s:" + hmac(sessionKey, "access-session:v1:" + scope).substring(0, 16);
    }

    /** Records who signed in to an MCP auth session, so later tool calls carry the same person. */
    public void linkMcpSession(String mcpSessionId, String studentId) {
        if (mcpSessionId == null || !AccessEvent.isStudentId(studentId)) {
            return;
        }
        try {
            sessions.updateStudentId(mcpSessionId, studentId);
            synchronized (cache) {
                cache.remove("a:" + mcpSessionId);
                cache.entrySet().removeIf(entry -> entry.getKey().startsWith("t:"));
            }
        } catch (RuntimeException exception) {
            log.warn("access identity not stored: {}", exception.getClass().getSimpleName());
        }
    }

    /** Forgets cached identities of an MCP session after a logout, so the next call is looked up again. */
    public void evictMcpSession(String mcpSessionId) {
        synchronized (cache) {
            if (mcpSessionId != null) {
                cache.remove("a:" + mcpSessionId);
            }
            cache.entrySet().removeIf(entry -> entry.getKey().startsWith("t:"));
        }
    }

    /**
     * Student id of an MCP caller, or null: the auth session the call resolved, else the session
     * bound to its transport. One indexed lookup per minute per session at most, off the request
     * thread; the caller waits at most {@link #LOOKUP_WAIT_MILLIS}.
     */
    public String mcpStudentId(String mcpSessionId, String transportId) {
        if (mcpSessionId != null) {
            return cached("a:" + mcpSessionId, sessions::findStudentIdBySessionId, mcpSessionId);
        }
        if (transportId != null) {
            return cached("t:" + transportId, sessions::findStudentIdByTransportId, transportId);
        }
        return null;
    }

    private String cached(String cacheKey, BiFunction<String, Instant, List<String>> lookup, String id) {
        Cached hit;
        synchronized (cache) {
            hit = cache.get(cacheKey);
        }
        if (hit != null && hit.expiresAt() > clock.millis()) {
            return hit.studentId();
        }
        String stale = hit == null ? null : hit.studentId();
        CompletableFuture<String> loaded = new CompletableFuture<>();
        try {
            lookups.execute(() -> loaded.complete(load(cacheKey, lookup, id, stale)));
            return loaded.get(LOOKUP_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException | TimeoutException | ExecutionException exception) {
            return stale;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return stale;
        }
    }

    private String load(String cacheKey, BiFunction<String, Instant, List<String>> lookup, String id, String stale) {
        try {
            List<String> rows = lookup.apply(id, clock.instant());
            String studentId = !rows.isEmpty() && AccessEvent.isStudentId(rows.get(0)) ? rows.get(0) : null;
            synchronized (cache) {
                cache.put(cacheKey, new Cached(studentId, clock.millis() + CACHE_MILLIS));
            }
            return studentId;
        } catch (RuntimeException exception) {
            log.debug("access identity lookup failed: {}", exception.getClass().getSimpleName());
            return stale;
        }
    }

    private static String hmac(byte[] secret, String message) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(secret, HMAC));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static byte[] randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private record Cached(String studentId, long expiresAt) {
    }
}
