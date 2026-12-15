package com.ssuai.domain.auth.saint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Optional;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

class SaintSessionStoreTests {

    private static final Instant T0 = Instant.parse("2026-05-16T10:00:00Z");
    private static final String COOKIE = "MYSAPSSO2=portal-session-abc; JSESSIONID=jsess-xyz";

    @Test
    void putThenCookiesReturnsPlaintext() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));

        store.put("20231234", new PortalCookies(COOKIE));

        Optional<PortalCookies> read = store.cookies("20231234");
        assertThat(read).isPresent();
        assertThat(read.get().rawCookieHeader()).isEqualTo(COOKIE);
        assertThat(store.has("20231234")).isTrue();
    }

    @Test
    void missingStudentIdReturnsEmpty() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));

        assertThat(store.cookies("nope")).isEmpty();
        assertThat(store.has("nope")).isFalse();
    }

    @Test
    void blankStudentIdLookupReturnsEmpty() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.put("20231234", new PortalCookies(COOKIE));

        assertThat(store.cookies(null)).isEmpty();
        assertThat(store.cookies("")).isEmpty();
        assertThat(store.cookies("   ")).isEmpty();
    }

    @Test
    void putRejectsBlankInputs() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));

        assertThatThrownBy(() -> store.put(null, new PortalCookies(COOKIE)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.put("", new PortalCookies(COOKIE)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.put("20231234", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PortalCookies(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PortalCookies(""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void expiredEntryIsDroppedOnRead() {
        MutableClock clock = new MutableClock(T0);
        SaintSessionStore store = new SaintSessionStore(
                properties(Duration.ofMinutes(30), ""), clock, new SecureRandom());
        store.put("20231234", new PortalCookies(COOKIE));

        clock.advance(Duration.ofMinutes(31));

        assertThat(store.cookies("20231234")).isEmpty();
        assertThat(store.size()).isZero();
    }

    @Test
    void invalidateRemovesEntry() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.put("20231234", new PortalCookies(COOKIE));

        store.invalidate("20231234");

        assertThat(store.cookies("20231234")).isEmpty();
    }

    @Test
    void invalidateBlankStudentIdIsNoOp() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.put("20231234", new PortalCookies(COOKIE));

        store.invalidate(null);
        store.invalidate("");

        assertThat(store.has("20231234")).isTrue();
    }

    @Test
    void lruEvictionWhenOverCapacity() {
        SaintSessionProperties props = properties(Duration.ofHours(1), "");
        props.setMaxSessions(3);
        SaintSessionStore store = new SaintSessionStore(
                props, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom());

        store.put("a", new PortalCookies("ca"));
        store.put("b", new PortalCookies("cb"));
        store.put("c", new PortalCookies("cc"));
        // Touch "a" so the LRU eviction order targets "b" next.
        store.cookies("a");
        store.put("d", new PortalCookies("cd"));

        assertThat(store.has("a")).isTrue();
        assertThat(store.has("b")).isFalse();
        assertThat(store.has("c")).isTrue();
        assertThat(store.has("d")).isTrue();
    }

    @Test
    void longCookieHeaderRoundTripsLossless() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        String longHeader = "MYSAPSSO2=" + "a".repeat(2048) + "; JSESSIONID=" + "b".repeat(1024);

        store.put("20231234", new PortalCookies(longHeader));

        assertThat(store.cookies("20231234").orElseThrow().rawCookieHeader())
                .isEqualTo(longHeader);
    }

    @Test
    void differentEntriesAreIsolated() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));

        store.put("20231234", new PortalCookies("cookie-A"));
        store.put("20235678", new PortalCookies("cookie-B"));

        assertThat(store.cookies("20231234").orElseThrow().rawCookieHeader()).isEqualTo("cookie-A");
        assertThat(store.cookies("20235678").orElseThrow().rawCookieHeader()).isEqualTo("cookie-B");
    }

    @Test
    void rewritingSameStudentIdReplacesPriorCookies() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));

        store.put("20231234", new PortalCookies("old"));
        store.put("20231234", new PortalCookies("new"));

        assertThat(store.cookies("20231234").orElseThrow().rawCookieHeader()).isEqualTo("new");
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void exactMcpCredentialCopyIsIndependentFromWebNamespace() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.putForSession("web-owner", "upstream-user", new PortalCookies("serialized-session"));

        assertThat(store.copyForSession("web-owner", "mcp-owner")).isTrue();
        store.invalidate("web-owner");

        assertThat(store.cookies("web-owner")).isEmpty();
        assertThat(store.session("mcp-owner").orElseThrow().studentId())
                .isEqualTo("upstream-user");
    }

    @Test
    void refreshedRusaintStateIsPersistedAfterAProviderCall() {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.putForSession("mcp-owner", "upstream-user", new PortalCookies("state-v1"));

        store.withSession("mcp-owner", session -> {
            session.cookies().refreshSessionJson("state-v2");
            return null;
        });

        assertThat(store.cookies("mcp-owner").orElseThrow().sessionJson()).isEqualTo("state-v2");
        assertThat(store.session("mcp-owner").orElseThrow().credentialVersion()).isEqualTo(2L);
    }

    @Test
    void oneHundredConcurrentMixedCallsRemainOnOneCanonicalSession() throws Exception {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.putForSession("mcp-owner", "upstream-user", new PortalCookies("serialized-session"));
        ExecutorService executor = Executors.newFixedThreadPool(12);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int index = 0; index < 100; index++) {
                calls.add(() -> store.withSession(
                        "mcp-owner",
                        session -> "upstream-user".equals(session.studentId())
                                && "serialized-session".equals(session.cookies().sessionJson())));
            }
            for (Future<Boolean> result : executor.invokeAll(calls)) {
                assertThat(result.get()).isTrue();
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(store.health("mcp-owner").orElseThrow().health().name()).isEqualTo("VALID");
    }

    @Test
    void emptyEncryptionKeyBootsWithEphemeralKey() {
        SaintSessionStore store = new SaintSessionStore(
                properties(Duration.ofMinutes(30), ""),
                Clock.fixed(T0, ZoneOffset.UTC),
                new SecureRandom());

        store.put("20231234", new PortalCookies(COOKIE));

        assertThat(store.cookies("20231234").orElseThrow().rawCookieHeader()).isEqualTo(COOKIE);
    }

    @Test
    void configuredBase64KeyRoundTrips() {
        byte[] keyBytes = new byte[32];
        new SecureRandom().nextBytes(keyBytes);
        String base64Key = Base64.getEncoder().encodeToString(keyBytes);

        SaintSessionStore store = new SaintSessionStore(
                properties(Duration.ofMinutes(30), base64Key),
                Clock.fixed(T0, ZoneOffset.UTC),
                new SecureRandom());

        store.put("20231234", new PortalCookies(COOKIE));

        assertThat(store.cookies("20231234").orElseThrow().rawCookieHeader()).isEqualTo(COOKIE);
    }

    @Test
    void shortConfiguredKeyFailsAtBoot() {
        SaintSessionProperties props = properties(Duration.ofMinutes(30), "too-short-for-aes-256");

        assertThatThrownBy(() -> new SaintSessionStore(props, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
    }

    @Test
    void fingerprintIsStableAndShort() {
        String fp1 = SaintSessionStore.fingerprint("20231234");
        String fp2 = SaintSessionStore.fingerprint("20231234");
        String fp3 = SaintSessionStore.fingerprint("20235678");

        assertThat(fp1).hasSize(8);
        assertThat(fp1).isEqualTo(fp2);
        assertThat(fp1).isNotEqualTo(fp3);
    }

    @Test
    void callsPastTheConcurrencyBoundAreRefusedAsRateLimitedAndThePlaceIsReturned() throws Exception {
        SaintSessionProperties props = properties(Duration.ofMinutes(30), "");
        props.setMaxConcurrentCalls(1);
        props.setCallWait(Duration.ofMillis(50));
        SaintSessionStore store = new SaintSessionStore(props, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom());
        store.put("20210001", new PortalCookies("state-a"));
        store.put("20210002", new PortalCookies("state-b"));

        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = executor.submit(() -> store.withSession("20210001", session -> {
                inside.countDown();
                try {
                    release.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                return "done";
            }));
            inside.await();

            assertThatThrownBy(() -> store.withSession("20210002", session -> "never"))
                    .isInstanceOf(com.ssuai.global.exception.ConnectorRateLimitedException.class);

            release.countDown();
            assertThat(slow.get()).isEqualTo("done");
            String afterRelease = store.withSession("20210002", session -> "now");
            assertThat(afterRelease).isEqualTo("now");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void oneSessionCannotQueueMoreCallsThanItsWaitingLimit() throws Exception {
        SaintSessionStore store = ephemeralStore(T0, Duration.ofMinutes(30));
        store.put("20210001", new PortalCookies("state-a"));
        store.put("20210002", new PortalCookies("state-b"));
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        Thread holder = new Thread(() -> store.withSession("20210001", session -> {
            inside.countDown();
            try {
                release.await();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            return "held";
        }));
        threads.add(holder);
        holder.start();
        inside.await();
        try {
            for (int i = 0; i < SaintSessionStore.MAX_WAITING_PER_SESSION; i++) {
                Thread waiter = new Thread(() -> store.withSession("20210001", session -> "queued"));
                threads.add(waiter);
                waiter.start();
                while (waiter.getState() != Thread.State.WAITING) {
                    Thread.onSpinWait();
                }
            }

            assertThatThrownBy(() -> store.withSession("20210001", session -> "one too many"))
                    .isInstanceOf(com.ssuai.global.exception.ConnectorRateLimitedException.class);
            // Another student's call is not behind that queue.
            String other = store.withSession("20210002", session -> "other");
            assertThat(other).isEqualTo("other");
        } finally {
            release.countDown();
            for (Thread thread : threads) {
                thread.join(5_000);
            }
        }
    }

    @Test
    void unreadableAnswerOnALongIdleSessionIsReportedAsExpired() {
        MutableClock clock = new MutableClock(T0);
        SaintSessionStore store = new SaintSessionStore(
                properties(Duration.ofDays(7), ""), clock, new SecureRandom());
        store.put("20231234", new PortalCookies(COOKIE));

        clock.advance(SaintSessionStore.STALE_AFTER.plusMinutes(1));

        assertThatThrownBy(() -> store.withSession("20231234", session -> {
            throw new com.ssuai.global.exception.ConnectorParseException();
        })).isInstanceOf(com.ssuai.global.exception.SaintSessionExpiredException.class);
    }

    @Test
    void unreadableAnswerOnARecentlyUsedSessionStaysAParseError() {
        MutableClock clock = new MutableClock(T0);
        SaintSessionStore store = new SaintSessionStore(
                properties(Duration.ofDays(7), ""), clock, new SecureRandom());
        store.put("20231234", new PortalCookies(COOKIE));

        // Fresh session: a real parser problem must not sign the user out.
        assertThatThrownBy(() -> store.withSession("20231234", session -> {
            throw new com.ssuai.global.exception.ConnectorParseException();
        })).isInstanceOf(com.ssuai.global.exception.ConnectorParseException.class);

        // Idle time counts from the last successful call, not from sign-in.
        clock.advance(Duration.ofMinutes(25));
        String used = store.withSession("20231234", session -> "ok");
        assertThat(used).isEqualTo("ok");
        clock.advance(Duration.ofMinutes(25));
        assertThatThrownBy(() -> store.withSession("20231234", session -> {
            throw new com.ssuai.global.exception.ConnectorParseException();
        })).isInstanceOf(com.ssuai.global.exception.ConnectorParseException.class);

        // Other failures on an idle session are not expiry either.
        clock.advance(Duration.ofHours(3));
        assertThatThrownBy(() -> store.withSession("20231234", session -> {
            throw new com.ssuai.global.exception.ConnectorUnavailableException(new java.io.IOException("down"));
        })).isInstanceOf(com.ssuai.global.exception.ConnectorUnavailableException.class);
    }

    @Test
    void callsPastThePendingBoundAreRefusedAtOnce() throws Exception {
        SaintSessionProperties props = properties(Duration.ofMinutes(30), "");
        props.setMaxPendingCalls(1);
        props.setCallWait(Duration.ofSeconds(30));
        SaintSessionStore store = new SaintSessionStore(props, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom());
        store.put("20231234", new PortalCookies("state-a"));
        store.put("20231235", new PortalCookies("state-b"));
        java.util.concurrent.CountDownLatch inside = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> slow = executor.submit(() -> store.withSession("20231234", session -> {
                inside.countDown();
                try {
                    release.await();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                return "done";
            }));
            inside.await();

            long start = System.nanoTime();
            assertThatThrownBy(() -> store.withSession("20231235", session -> "never"))
                    .isInstanceOf(com.ssuai.global.exception.ConnectorRateLimitedException.class);
            // Refused without waiting out the 30 second call wait.
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));

            release.countDown();
            assertThat(slow.get()).isEqualTo("done");
            String afterRelease = store.withSession("20231235", session -> "now");
            assertThat(afterRelease).isEqualTo("now");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void fingerprintForBlankIsNone() {
        assertThat(SaintSessionStore.fingerprint(null)).isEqualTo("none");
        assertThat(SaintSessionStore.fingerprint("")).isEqualTo("none");
        assertThat(SaintSessionStore.fingerprint("   ")).isEqualTo("none");
    }

    private static SaintSessionStore ephemeralStore(Instant now, Duration ttl) {
        return new SaintSessionStore(
                properties(ttl, ""),
                Clock.fixed(now, ZoneOffset.UTC),
                new SecureRandom());
    }

    private static SaintSessionProperties properties(Duration ttl, String encryptionKey) {
        SaintSessionProperties props = new SaintSessionProperties();
        props.setTtl(ttl);
        props.setEncryptionKey(encryptionKey);
        return props;
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration delta) {
            instant = instant.plus(delta);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
