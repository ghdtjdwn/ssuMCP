package com.ssuai.domain.campus.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.campus.connector.AcademicCalendarConnector;
import com.ssuai.domain.campus.dto.AcademicCalendarEvent;
import com.ssuai.global.exception.ConnectorUnavailableException;

class AcademicCalendarServiceTests {

    private static final List<AcademicCalendarEvent> EVENTS =
            List.of(new AcademicCalendarEvent("2026-03-02", null, "개강", "학사"));

    private final AcademicCalendarConnector connector = mock(AcademicCalendarConnector.class);
    private final MovingClock clock = new MovingClock(Instant.parse("2026-12-17T00:00:00Z"));
    private final AcademicCalendarService service = new AcademicCalendarService(connector, clock);

    @Test
    void sameYearIsFetchedOnce() {
        when(connector.fetchCalendar(2026)).thenReturn(EVENTS);

        assertThat(service.getCalendar(2026)).isEqualTo(EVENTS);
        assertThat(service.getCalendar(2026)).isEqualTo(EVENTS);

        verify(connector, times(1)).fetchCalendar(2026);
    }

    @Test
    void yearOutOfRangeIsRejectedWithoutAFetch() {
        assertThatThrownBy(() -> service.getCalendar(1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("받은 값: 1");
        verify(connector, times(0)).fetchCalendar(anyInt());
    }

    @Test
    void differentYearsAreCachedSeparatelyAndRefetchedAfterTtl() {
        when(connector.fetchCalendar(anyInt())).thenReturn(EVENTS);

        service.getCalendar(2026);
        service.getCalendar(2027);
        clock.advance(AcademicCalendarService.CACHE_TTL.plusSeconds(1));
        service.getCalendar(2026);

        verify(connector, times(2)).fetchCalendar(2026);
        verify(connector, times(1)).fetchCalendar(2027);
    }

    @Test
    void concurrentCallersShareOneFetch() throws Exception {
        CountDownLatch fetchStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger fetches = new AtomicInteger();
        when(connector.fetchCalendar(2026)).thenAnswer(invocation -> {
            fetches.incrementAndGet();
            fetchStarted.countDown();
            release.await(5, TimeUnit.SECONDS);
            return EVENTS;
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<List<AcademicCalendarEvent>> first = executor.submit(() -> service.getCalendar(2026));
            assertThat(fetchStarted.await(5, TimeUnit.SECONDS)).isTrue();
            Future<List<AcademicCalendarEvent>> second = executor.submit(() -> service.getCalendar(2026));
            release.countDown();

            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo(EVENTS);
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo(EVENTS);
            assertThat(fetches.get()).isEqualTo(1);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void failureIsRememberedThenRetriedAfterFailureWindow() {
        when(connector.fetchCalendar(2026))
                .thenThrow(new ConnectorUnavailableException())
                .thenReturn(EVENTS);

        assertThatThrownBy(() -> service.getCalendar(2026)).isInstanceOf(ConnectorUnavailableException.class);
        assertThatThrownBy(() -> service.getCalendar(2026)).isInstanceOf(ConnectorUnavailableException.class);
        verify(connector, times(1)).fetchCalendar(2026);

        clock.advance(AcademicCalendarService.FAILURE_TTL.plusSeconds(1));

        assertThat(service.getCalendar(2026)).isEqualTo(EVENTS);
        verify(connector, times(2)).fetchCalendar(2026);
    }

    @Test
    void emptyResultIsOnlyKeptForFailureWindow() {
        when(connector.fetchCalendar(2026)).thenReturn(List.of()).thenReturn(EVENTS);

        assertThat(service.getCalendar(2026)).isEmpty();
        assertThat(service.getCalendar(2026)).isEmpty();
        clock.advance(AcademicCalendarService.FAILURE_TTL.plusSeconds(1));

        assertThat(service.getCalendar(2026)).isEqualTo(EVENTS);
        verify(connector, times(2)).fetchCalendar(2026);
    }

    private static final class MovingClock extends Clock {

        private Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(now, zone);
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
