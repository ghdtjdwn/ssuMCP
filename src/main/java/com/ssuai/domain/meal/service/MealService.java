package com.ssuai.domain.meal.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import com.ssuai.domain.meal.connector.MealConnector;
import com.ssuai.domain.meal.dto.MealClosure;
import com.ssuai.domain.meal.dto.MealItem;
import com.ssuai.domain.meal.dto.MealResponse;
import com.ssuai.domain.meal.dto.MealRestaurant;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.ConnectorException;

@Service
public class MealService {

    private static final Logger log = LoggerFactory.getLogger(MealService.class);
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    static final Duration FAILURE_TTL = Duration.ofMinutes(2);
    public static final int MAX_WEEKS_FROM_TODAY = 9;

    private final MealConnector mealConnector;
    private final Executor mealFanOutExecutor;
    private final WeeklyMealCache cache;
    private final SingleFlightCache<FetchKey, FetchOutcome> fetches;

    @Autowired
    public MealService(
            MealConnector mealConnector,
            @Qualifier("mealFanOutExecutor") Executor mealFanOutExecutor,
            WeeklyMealCache cache
    ) {
        this(mealConnector, mealFanOutExecutor, cache, Clock.systemUTC());
    }

    MealService(MealConnector mealConnector, Executor mealFanOutExecutor, WeeklyMealCache cache, Clock clock) {
        this.mealConnector = mealConnector;
        this.mealFanOutExecutor = mealFanOutExecutor;
        this.cache = cache;
        this.fetches = SingleFlightCache.lruBounded("meal fetch", FAILURE_TTL, clock, 256);
    }

    /**
     * Whether {@code date} is within the range the REST and MCP adapters accept. An uncached day costs
     * one school request per restaurant and stays in {@link WeeklyMealCache} until it is in the past.
     * 9 weeks from today covers every weekday of the ±8-week Monday range of the weekly tools (ADR 0046).
     */
    public static boolean isWithinLookupRange(LocalDate date) {
        LocalDate today = LocalDate.now(SEOUL_ZONE);
        return !date.isBefore(today.minusWeeks(MAX_WEEKS_FROM_TODAY))
                && !date.isAfter(today.plusWeeks(MAX_WEEKS_FROM_TODAY));
    }

    public MealResponse getTodayMeal() {
        return getMeal(LocalDate.now(SEOUL_ZONE));
    }

    public MealResponse getMeal(LocalDate date) {
        List<CompletableFuture<FetchOutcome>> futures = Arrays.stream(MealRestaurant.values())
                .map(restaurant -> CompletableFuture.supplyAsync(
                        () -> fetchMeal(date, restaurant),
                        mealFanOutExecutor))
                .toList();
        List<FetchOutcome> outcomes = futures.stream()
                .map(CompletableFuture::join)
                .toList();

        List<MealItem> meals = new ArrayList<>();
        List<MealClosure> closures = new ArrayList<>();
        int failureCount = 0;
        ConnectorException lastFailure = null;

        for (FetchOutcome outcome : outcomes) {
            if (outcome.failure() == null) {
                meals.addAll(outcome.partial().meals());
                closures.addAll(outcome.partial().closures());
            } else {
                failureCount++;
                ConnectorException exception = outcome.failure();
                lastFailure = exception;
                closures.add(new MealClosure(
                        outcome.restaurant().displayName(),
                        "조회 실패: " + exception.getErrorCode().name()));
            }
        }

        if (failureCount == MealRestaurant.values().length) {
            throw lastFailure;
        }

        return new MealResponse(date, List.copyOf(meals), List.copyOf(closures));
    }

    public MealResponse getMealForRestaurant(LocalDate date, MealRestaurant restaurant) {
        FetchOutcome outcome = fetchMeal(date, restaurant);
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        return outcome.partial();
    }

    /**
     * Concurrent requests for the same (date, restaurant) share one upstream fetch, and a failure is
     * kept for {@link #FAILURE_TTL}: the connector spaces calls per restaurant under a lock, so a slow
     * or unparsable page refetched by every request queued request threads behind each other.
     */
    private FetchOutcome fetchMeal(LocalDate date, MealRestaurant restaurant) {
        Optional<MealResponse> cached = cache == null
                ? Optional.empty()
                : cache.find(date, restaurant);
        if (cached.isPresent()) {
            return new FetchOutcome(restaurant, cached.get(), null);
        }
        return fetches.getWithEntry(new FetchKey(date, restaurant), key -> {
            try {
                MealResponse fresh = mealConnector.fetchMeal(date, restaurant);
                if (cache != null) {
                    cache.put(date, restaurant, fresh);
                }
                // A success is kept by WeeklyMealCache (refreshed daily), not here.
                return fetches.newEntry(new FetchOutcome(restaurant, fresh, null), Duration.ZERO);
            } catch (ConnectorException exception) {
                log.warn("meal fan-out failure: restaurant={} date={} code={}",
                        restaurant.displayName(), date, exception.getErrorCode().name());
                return fetches.newEntry(new FetchOutcome(restaurant, null, exception));
            }
        });
    }

    private record FetchKey(LocalDate date, MealRestaurant restaurant) {
    }

    private record FetchOutcome(
            MealRestaurant restaurant,
            MealResponse partial,
            ConnectorException failure
    ) {
    }
}
