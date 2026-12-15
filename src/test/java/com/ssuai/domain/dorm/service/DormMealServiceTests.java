package com.ssuai.domain.dorm.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.dorm.connector.DormMealConnector;
import com.ssuai.domain.meal.dto.WeeklyMealResponse;
import com.ssuai.global.exception.ConnectorUnavailableException;

class DormMealServiceTests {

    /** Wednesday 2026-05-06 12:00 KST. */
    private static final Instant WEDNESDAY_NOON = Instant.parse("2026-05-06T03:00:00Z");

    private final DormMealConnector connector = mock(DormMealConnector.class);
    private final MovingClock clock = new MovingClock(WEDNESDAY_NOON);
    private final DormMealService service = new DormMealService(connector, clock);

    private static WeeklyMealResponse week(int mondayDay) {
        return new WeeklyMealResponse(
                LocalDate.of(2026, 5, mondayDay), LocalDate.of(2026, 5, mondayDay + 6), List.of());
    }

    @Test
    void getThisWeekMealDelegatesToConnector() {
        WeeklyMealResponse expected = week(4);
        when(connector.fetchThisWeekMeal()).thenReturn(expected);

        assertThat(service.getThisWeekMeal()).isSameAs(expected);
        verify(connector).fetchThisWeekMeal();
    }

    @Test
    void getThisWeekMealPropagatesConnectorException() {
        when(connector.fetchThisWeekMeal())
                .thenThrow(new ConnectorUnavailableException(new RuntimeException("503")));

        assertThatThrownBy(service::getThisWeekMeal)
                .isInstanceOf(ConnectorUnavailableException.class);
    }

    @Test
    void repeatedRequestsShareOneUpstreamCallUntilTheMenuExpires() {
        when(connector.fetchThisWeekMeal()).thenReturn(week(4));

        service.getThisWeekMeal();
        clock.advance(DormMealService.MEAL_TTL.minusSeconds(1));
        service.getThisWeekMeal();
        verify(connector, times(1)).fetchThisWeekMeal();

        clock.advance(Duration.ofSeconds(2));
        service.getThisWeekMeal();
        verify(connector, times(2)).fetchThisWeekMeal();
    }

    @Test
    void failureIsRememberedBrieflyThenRetried() {
        when(connector.fetchThisWeekMeal())
                .thenThrow(new ConnectorUnavailableException(new RuntimeException("blocked")))
                .thenReturn(week(4));

        assertThatThrownBy(service::getThisWeekMeal).isInstanceOf(ConnectorUnavailableException.class);
        assertThatThrownBy(service::getThisWeekMeal).isInstanceOf(ConnectorUnavailableException.class);
        verify(connector, times(1)).fetchThisWeekMeal();

        clock.advance(DormMealService.FAILURE_TTL.plusSeconds(1));
        assertThat(service.getThisWeekMeal().startDate()).isEqualTo(LocalDate.of(2026, 5, 4));
        verify(connector, times(2)).fetchThisWeekMeal();
    }

    @Test
    void aNewWeekIsNotServedLastWeeksMenu() {
        // Sunday 23:50 KST, then Monday 00:05 KST: inside the menu TTL, but another week.
        clock.set(Instant.parse("2026-05-10T14:50:00Z"));
        when(connector.fetchThisWeekMeal()).thenReturn(week(4), week(11));

        assertThat(service.getThisWeekMeal().startDate()).isEqualTo(LocalDate.of(2026, 5, 4));
        clock.advance(Duration.ofMinutes(15));
        assertThat(service.getThisWeekMeal().startDate()).isEqualTo(LocalDate.of(2026, 5, 11));
    }

    private static final class MovingClock extends Clock {

        private Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        void set(Instant instant) {
            now = instant;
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
