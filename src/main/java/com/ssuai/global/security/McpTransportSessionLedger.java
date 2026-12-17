package com.ssuai.global.security;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Which client address opened each live MCP transport session, so one address cannot fill the
 * transport's session pool by itself (ADR 0110 보완 13).
 *
 * <p>The transport keeps its own session map and exposes neither its size nor its owners. This
 * mirrors it from what the filter sees: a session starts when a response first carries
 * {@code Mcp-Session-Id}, stays alive while requests name it, and ends on {@code DELETE} or
 * after the transport's idle timeout. A session the transport dropped for another reason is
 * still counted here until it idles out, so the count errs high, never low.</p>
 */
final class McpTransportSessionLedger {

    private record Entry(String clientIp, long lastSeenNanos) {
    }

    private static final long CAP_SWEEP_INTERVAL_NANOS = Duration.ofMinutes(1).toNanos();

    private final Map<String, Entry> sessions = new ConcurrentHashMap<>();
    private final Map<String, Integer> openPerIp = new ConcurrentHashMap<>();
    private final int maxPerIp;
    private final long idleNanos;
    private final LongSupplier nanoClock;
    private final AtomicLong lastCapSweepNanos;

    McpTransportSessionLedger(int maxPerIp, Duration idleTimeout) {
        this(maxPerIp, idleTimeout, System::nanoTime);
    }

    McpTransportSessionLedger(int maxPerIp, Duration idleTimeout, LongSupplier nanoClock) {
        this.maxPerIp = maxPerIp;
        this.idleNanos = idleTimeout.toNanos();
        this.nanoClock = nanoClock;
        this.lastCapSweepNanos = new AtomicLong(nanoClock.getAsLong() - CAP_SWEEP_INTERVAL_NANOS);
    }

    /** False when this address already holds its share; zero or less turns the cap off. */
    boolean mayOpen(String clientIp) {
        if (maxPerIp <= 0 || openPerIp.getOrDefault(clientIp, 0) < maxPerIp) {
            return true;
        }
        // Sessions that idled out since the last sweep no longer count against it. At most one
        // sweep a minute: an address at its share must not buy a full scan with every request.
        long now = nanoClock.getAsLong();
        long last = lastCapSweepNanos.get();
        if (now - last < CAP_SWEEP_INTERVAL_NANOS || !lastCapSweepNanos.compareAndSet(last, now)) {
            return false;
        }
        sweep();
        return openPerIp.getOrDefault(clientIp, 0) < maxPerIp;
    }

    void opened(String sessionId, String clientIp) {
        // Count first: a DELETE racing in between must find the count it releases.
        openPerIp.merge(clientIp, 1, Integer::sum);
        if (sessions.putIfAbsent(sessionId, new Entry(clientIp, nanoClock.getAsLong())) != null) {
            release(clientIp);
        }
    }

    void touched(String sessionId) {
        sessions.computeIfPresent(sessionId, (id, entry) -> new Entry(entry.clientIp(), nanoClock.getAsLong()));
    }

    void closed(String sessionId) {
        Entry entry = sessions.remove(sessionId);
        if (entry != null) {
            release(entry.clientIp());
        }
    }

    /** Forgets sessions the transport has idled out. */
    void sweep() {
        long now = nanoClock.getAsLong();
        sessions.forEach((id, entry) -> {
            if (now - entry.lastSeenNanos() > idleNanos && sessions.remove(id, entry)) {
                release(entry.clientIp());
            }
        });
    }

    int size() {
        return sessions.size();
    }

    private void release(String clientIp) {
        openPerIp.computeIfPresent(clientIp, (ip, count) -> count > 1 ? count - 1 : null);
    }
}
