package com.ssuai.domain.lms.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AnnouncementSummary;

/** H1: entries really expire, and each cache stays inside its estimated byte budget. */
class LmsUserCacheBoundsTests {

    private static final URI HOST = URI.create("https://canvas.ssu.ac.kr");
    private static final long MIB = 1024 * 1024;

    private final MutableClock clock = new MutableClock();

    private static LmsProviderSession session(String owner) {
        return new LmsProviderSession("student-" + owner, new LmsCookies("a=1", owner, 1L), 1L,
                Instant.parse("2026-12-02T00:00:00Z"));
    }

    /** The worst announcements entry: 20 announcements with full 300-char Korean previews. */
    private static List<AnnouncementSummary> announcements(int owner) {
        List<AnnouncementSummary> list = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String preview = ("이번 주 실습 안내입니다. " + owner + " ").repeat(30).substring(0, 300);
            list.add(new AnnouncementSummary(i, 1, "과목 이름 " + owner, "공지 제목 " + i + " 안내",
                    "2026-11-30T00:00:00Z", new String(preview.toCharArray()), true, 1));
        }
        return List.copyOf(list);
    }

    @Test
    void expiredEntriesAreDroppedOnTheNextWrite() {
        LmsUserCache<String> cache = new LmsUserCache<>("t", Duration.ofMinutes(5), 2_000, 64 * MIB, HOST, clock);
        for (int i = 0; i < 2_000; i++) {
            cache.value("owner-" + i, session("owner-" + i), "k", () -> "value");
        }
        clock.advance(Duration.ofMinutes(6));

        cache.value("late", session("late"), "k", () -> "value");

        assertThat(cache.size()).isEqualTo(1);
    }

    @Test
    void theByteBudgetHoldsAndOldestEntriesGoFirst() {
        long budget = 8 * MIB;
        LmsUserCache<List<AnnouncementSummary>> cache =
                new LmsUserCache<>("ann", Duration.ofMinutes(5), 2_000, budget, HOST, clock);
        for (int i = 0; i < 2_000; i++) {
            int owner = i;
            cache.value("owner-" + i, session("owner-" + i), "k", () -> announcements(owner));
        }

        assertThat(cache.weight()).isLessThanOrEqualTo(budget);
        assertThat(cache.size()).isLessThan(2_000);
        int[] reloads = {0};
        cache.value("owner-1999", session("owner-1999"), "k", () -> {
            reloads[0]++;
            return announcements(1999);
        });
        assertThat(reloads[0]).isZero(); // the most recent entry survived
    }

    @Test
    void aValueAboveTheWholeBudgetIsReturnedButNotKept() {
        LmsUserCache<String> cache = new LmsUserCache<>("t", Duration.ofMinutes(5), 10, 1_000, HOST, clock);

        assertThat(cache.value("a", session("a"), "k", () -> "x".repeat(10_000))).hasSize(10_000);
        assertThat(cache.size()).isZero();
    }

    @Test
    void theEstimateDoesNotUnderstateTheHeapAFullCacheRetains() throws Exception {
        long budget = 8 * MIB;
        LmsUserCache<List<AnnouncementSummary>> cache =
                new LmsUserCache<>("ann", Duration.ofMinutes(5), 2_000, budget, HOST, clock);
        long before = settledHeap();
        for (int i = 0; i < 2_000; i++) {
            int owner = i;
            cache.value("owner-" + i, session("owner-" + i), "k", () -> announcements(owner));
        }
        long retained = settledHeap() - before;

        // Keys, session strings and GC noise get a margin on top of the estimated budget.
        assertThat(retained).isLessThan(budget + 4 * MIB);
        assertThat(cache.weight()).isLessThanOrEqualTo(budget);
    }

    private static long settledHeap() throws InterruptedException {
        Runtime runtime = Runtime.getRuntime();
        for (int i = 0; i < 3; i++) {
            System.gc();
            Thread.sleep(100);
        }
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-02T01:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
