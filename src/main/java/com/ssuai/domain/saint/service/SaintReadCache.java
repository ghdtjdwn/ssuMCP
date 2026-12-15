package com.ssuai.domain.saint.service;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.saint.SaintSessionStore;
import com.ssuai.domain.auth.saint.SaintSessionStore.SaintProviderSession;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.SaintSessionExpiredException;

/**
 * Short per-session cache for the slow u-SAINT reads other than the timetable (grades, chapel,
 * graduation, scholarships), like {@link SaintScheduleCache}. Each takes 10 to 50 seconds against
 * u-SAINT, and a reload, a second tab, the web app and the chat tool asking for the same thing each
 * paid that again. Concurrent identical reads share one call; a failure is not cached, so the next
 * request tries again.
 *
 * <p>Keyed by the store key the caller is already authorized for (the student id on the web, the
 * credential key of one MCP login), so one person's result is never served to another. A cached
 * result is served only while that session still exists: after logout or revocation the read fails
 * as expired, exactly as an uncached read does.
 */
@Component
public class SaintReadCache {

    /**
     * One student uses about five entries (four reads and the chapel count), so this holds about 400
     * students inside one TTL. At 400 entries a local run with 200 students evicted 188 of 200 results
     * before their second read. Entries are a few KB each.
     */
    static final int CAPACITY = 2000;

    private final SaintSessionStore sessionStore;
    private final SingleFlightCache<Key, Optional<Object>> cache;

    @Autowired
    public SaintReadCache(
            SaintSessionStore sessionStore,
            @Value("${ssuai.saint.read-cache-ttl:10m}") Duration ttl) {
        this(sessionStore, ttl, Clock.systemUTC());
    }

    SaintReadCache(SaintSessionStore sessionStore, Duration ttl, Clock clock) {
        this.sessionStore = sessionStore;
        this.cache = SingleFlightCache.lruBounded("saint read cache", ttl, clock, CAPACITY);
    }

    /** {@code part} tells requests of one kind apart (a year and semester); null when there is one. */
    @SuppressWarnings("unchecked")
    public <T> T read(String kind, String sessionKey, Object part, Function<SaintProviderSession, T> read) {
        if (!sessionStore.has(sessionKey)) {
            throw new SaintSessionExpiredException();
        }
        // Optional: the cache refuses null, and a read with nothing to return is still an answer.
        return (T) cache.get(new Key(kind, sessionKey, part),
                key -> Optional.ofNullable((Object) sessionStore.withSession(sessionKey, read))).orElse(null);
    }

    private record Key(String kind, String sessionKey, Object part) {
    }
}
