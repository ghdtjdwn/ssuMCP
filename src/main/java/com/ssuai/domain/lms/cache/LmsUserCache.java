package com.ssuai.domain.lms.cache;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.LmsSessionExpiredException;

/**
 * One per-user LMS cache. Keys always carry the owner's credential key and login time, so an
 * entry is never visible to another user or to a later login of the same user; failures are never
 * cached (SingleFlightCache), so an upstream error never becomes an empty result.
 */
public final class LmsUserCache<V> {

    /** {@code part} distinguishes entries of one owner (term id, course id, ...). */
    record Key(String owner, Instant loginAt, Object part) {}

    /** A cached value and when it was fetched from the LMS. */
    public record Fetched<V>(V value, Instant fetchedAt) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    /** Unserializable values count as this much (fails safe: they are evicted sooner). */
    private static final long UNKNOWN_WEIGHT = 64 * 1024;

    private final SingleFlightCache<Key, Fetched<V>> cache;
    private final URI bearerHost;
    private final Clock clock;

    /**
     * @param maxBytes   estimated heap this cache may hold, see {@link #estimatedBytes(Object)}
     * @param bearerHost the LearningX API host whose {@code xn_api_token} a login depends on
     */
    public LmsUserCache(String label, Duration ttl, int capacity, long maxBytes, URI bearerHost, Clock clock) {
        this.cache = SingleFlightCache.weightBounded(label, ttl, clock, capacity, maxBytes,
                fetched -> estimatedBytes(fetched.value()));
        this.bearerHost = bearerHost;
        this.clock = clock;
    }

    public Fetched<V> get(String owner, LmsProviderSession session, Object part, Supplier<V> loader) {
        return get(owner, session, part, loader, value -> true);
    }

    /** As {@link #get}, but a value failing {@code complete} is returned without being kept. */
    public Fetched<V> get(String owner, LmsProviderSession session, Object part, Supplier<V> loader,
            java.util.function.Predicate<V> complete) {
        requireLiveBearer(session);
        return cache.getWithEntry(new Key(owner, session.loginAt(), part), key -> {
            Fetched<V> fetched = new Fetched<>(loader.get(), clock.instant());
            return complete.test(fetched.value()) ? cache.newEntry(fetched)
                    : cache.newEntry(fetched, Duration.ZERO);
        });
    }

    /** Heap estimate: twice the JSON size (UTF-16 strings plus object overhead) and a fixed 256. */
    static long estimatedBytes(Object value) {
        try {
            return 2L * JSON.writeValueAsBytes(value).length + 256;
        } catch (Exception unserializable) {
            return UNKNOWN_WEIGHT;
        }
    }

    long weight() {
        return cache.weight();
    }

    int size() {
        return cache.size();
    }

    public java.util.Optional<Fetched<V>> peek(String owner, LmsProviderSession session, Object part) {
        requireLiveBearer(session);
        return cache.peek(new Key(owner, session.loginAt(), part));
    }

    /**
     * A cached listing is an authorization input (ownership checks), so it is never used once the
     * login it came from can no longer reach the LMS: the caller gets AUTH_REQUIRED, as upstream would.
     */
    private void requireLiveBearer(LmsProviderSession session) {
        if (session.cookies().bearerExpired(bearerHost, clock.instant())) {
            throw new LmsSessionExpiredException("LMS bearer credential has expired");
        }
    }

    public V value(String owner, LmsProviderSession session, Object part, Supplier<V> loader) {
        return get(owner, session, part, loader).value();
    }
}
