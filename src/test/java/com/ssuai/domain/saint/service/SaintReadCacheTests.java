package com.ssuai.domain.saint.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.auth.saint.SaintSessionProperties;
import com.ssuai.domain.auth.saint.SaintSessionStore;
import com.ssuai.global.exception.SaintSessionExpiredException;

class SaintReadCacheTests {

    private final MovingClock clock = new MovingClock();
    private final SaintSessionStore sessions = new SaintSessionStore(new SaintSessionProperties());
    private final SaintReadCache cache = new SaintReadCache(sessions, Duration.ofMinutes(10), clock);
    private final AtomicInteger upstreamCalls = new AtomicInteger();

    @Test
    void repeatedReadsShareOneUpstreamCallUntilTheTtlPasses() {
        sessions.put("20210001", new PortalCookies("state"));

        assertThat(read("grades", "20210001", null)).isEqualTo("grades#1");
        assertThat(read("grades", "20210001", null)).isEqualTo("grades#1");

        clock.advance(Duration.ofMinutes(11));
        assertThat(read("grades", "20210001", null)).isEqualTo("grades#2");
    }

    @Test
    void anotherStudentKindOrPartIsNeverServedSomeoneElsesResult() {
        sessions.put("20210001", new PortalCookies("state-a"));
        sessions.put("20210002", new PortalCookies("state-b"));

        assertThat(read("grades", "20210001", null)).isEqualTo("grades#1");
        assertThat(read("grades", "20210002", null)).isEqualTo("grades#2");
        assertThat(read("chapel", "20210001", "2026-1")).isEqualTo("chapel#3");
        assertThat(read("chapel", "20210001", "2026-2")).isEqualTo("chapel#4");
    }

    @Test
    void cachedResultIsNotServedAfterTheSessionIsGone() {
        sessions.put("20210001", new PortalCookies("state"));
        read("grades", "20210001", null);

        sessions.invalidate("20210001");

        assertThatThrownBy(() -> read("grades", "20210001", null))
                .isInstanceOf(SaintSessionExpiredException.class);
        assertThat(upstreamCalls).hasValue(1);
    }

    @Test
    void failedReadIsNotCached() {
        sessions.put("20210001", new PortalCookies("state"));

        assertThatThrownBy(() -> cache.read("grades", "20210001", null, session -> {
            throw new IllegalStateException("u-SAINT down");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(read("grades", "20210001", null)).isEqualTo("grades#1");
    }

    private String read(String kind, String sessionKey, Object part) {
        return cache.read(kind, sessionKey, part, session -> kind + "#" + upstreamCalls.incrementAndGet());
    }

    private static final class MovingClock extends Clock {

        private Instant now = Instant.parse("2026-12-15T00:00:00Z");

        void advance(Duration step) {
            now = now.plus(step);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
