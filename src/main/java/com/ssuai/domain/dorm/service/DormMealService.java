package com.ssuai.domain.dorm.service;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.ssuai.domain.dorm.connector.DormMealConnector;
import com.ssuai.domain.meal.dto.WeeklyMealResponse;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.ConnectorException;

/**
 * This week's dormitory menu, the same for every student, read from the dormitory site at most once
 * per {@link #MEAL_TTL}. Without this every request made its own upstream call, and the connector
 * spaces calls one second apart under a lock: a lunchtime burst queued request threads behind each
 * other for seconds each. A failure is kept for {@link #FAILURE_TTL}, so a site that blocks or is
 * down is asked again every few minutes, not on every request.
 */
@Service
public class DormMealService {

    static final Duration MEAL_TTL = Duration.ofMinutes(30);
    static final Duration FAILURE_TTL = Duration.ofMinutes(2);

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final DormMealConnector dormMealConnector;
    private final Clock clock;
    private final SingleFlightCache<LocalDate, Outcome> cache;

    /** Exactly one of the two is set. */
    private record Outcome(WeeklyMealResponse meal, ConnectorException failure) {
    }

    @Autowired
    public DormMealService(DormMealConnector dormMealConnector) {
        this(dormMealConnector, Clock.systemUTC());
    }

    DormMealService(DormMealConnector dormMealConnector, Clock clock) {
        this.dormMealConnector = dormMealConnector;
        this.clock = clock;
        this.cache = SingleFlightCache.lruBounded("dorm meal cache", MEAL_TTL, clock, 2);
    }

    public WeeklyMealResponse getThisWeekMeal() {
        // Keyed by the week's Monday (KST), so last week's menu is never served on Monday morning.
        LocalDate monday = LocalDate.now(clock.withZone(KST))
                .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        Outcome outcome = cache.getWithEntry(monday, week -> {
            try {
                return cache.newEntry(new Outcome(dormMealConnector.fetchThisWeekMeal(), null));
            } catch (ConnectorException failure) {
                return cache.newEntry(new Outcome(null, failure), FAILURE_TTL);
            }
        });
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        return outcome.meal();
    }
}
