package com.ssuai.domain.meal.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ssuai.domain.meal.connector.MealConnector;
import com.ssuai.domain.meal.dto.MealResponse;
import com.ssuai.domain.meal.dto.MealRestaurant;
import com.ssuai.global.exception.ConnectorException;

/**
 * 매일 06:00 KST와 애플리케이션 시작 시 이번 주와 다음 주 학식 데이터를 학교 페이지에서 긁어와
 * (date, restaurant) 쌍을 키로 보관한다. 캐시 미스는 service 계층에서 connector 직접 호출로
 * 처리하므로, 이 캐시가 비어 있어도 챗봇/REST API는 정상 동작한다.
 *
 * <p>학교 페이지는 요청마다 약 2초가 걸리고 동시에 초당 4건 정도만 처리한다. 그래서 캐시에 없는 한 주
 * (식당 6곳 × 7일 = 42건)는 약 14초가 걸린다. "다음 주 식단"이 자주 묻는 질문이라 다음 주도 미리 채운다.
 * 매일 다시 채우는 이유는 주중에 올라오는 다음 주 메뉴와 바뀐 메뉴를 하루 안에 반영하기 위해서다.
 *
 * <p>채우기는 전용 스레드 하나에서 한 건씩 한다(84건 × 약 2초 ≈ 3분). 사용자 조회가 쓰는 fan-out pool을
 * 비워 두고, 학교 페이지에도 동시 요청을 보내지 않기 위해서다.
 */
@Component
public class WeeklyMealCache {

    private static final Logger log = LoggerFactory.getLogger(WeeklyMealCache.class);
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final int DAYS_PER_WEEK = 7;

    private final MealConnector mealConnector;
    private final ConcurrentMap<CacheKey, MealResponse> entries = new ConcurrentHashMap<>();
    private final ExecutorService refresher = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("meal-cache-refresh").daemon().factory());

    public WeeklyMealCache(MealConnector mealConnector) {
        this.mealConnector = mealConnector;
    }

    @PostConstruct
    void warmCacheOnStartup() {
        refresher.execute(this::refreshCurrentAndNextWeek);  // does not hold up startup
    }

    @Scheduled(cron = "0 0 6 * * *", zone = "Asia/Seoul")
    public void refreshDaily() {
        refresher.execute(this::refreshCurrentAndNextWeek);  // does not hold the scheduler thread
    }

    @PreDestroy
    void stop() {
        refresher.shutdownNow();
    }

    void refreshCurrentAndNextWeek() {
        LocalDate monday = mondayOf(LocalDate.now(SEOUL_ZONE));
        log.info("meal cache refresh starting: weeksOf={},{}", monday, monday.plusWeeks(1));
        refreshWeek(monday);
        refreshWeek(monday.plusWeeks(1));
        // Keep last week for "지난주" questions; drop anything older.
        entries.keySet().removeIf(key -> key.date().isBefore(monday.minusWeeks(1)));
    }

    public Optional<MealResponse> find(LocalDate date, MealRestaurant restaurant) {
        return Optional.ofNullable(entries.get(new CacheKey(date, restaurant)));
    }

    public void put(LocalDate date, MealRestaurant restaurant, MealResponse response) {
        entries.put(new CacheKey(date, restaurant), response);
    }

    int size() {
        return entries.size();
    }

    private void refreshWeek(LocalDate anyDateInWeek) {
        LocalDate monday = mondayOf(anyDateInWeek);
        for (MealRestaurant restaurant : MealRestaurant.values()) {
            for (int offset = 0; offset < DAYS_PER_WEEK; offset++) {
                if (Thread.currentThread().isInterrupted()) {
                    return;  // shutting down
                }
                refreshOne(monday.plusDays(offset), restaurant);
            }
        }
        log.info("meal cache refresh completed: weekOf={} entries={}", monday, entries.size());
    }

    private void refreshOne(LocalDate date, MealRestaurant restaurant) {
        try {
            MealResponse fresh = mealConnector.fetchMeal(date, restaurant);
            entries.put(new CacheKey(date, restaurant), fresh);
        } catch (ConnectorException exception) {
            log.warn("meal cache refresh skipped: date={} restaurant={} code={}",
                    date, restaurant.displayName(), exception.getErrorCode().name());
        } catch (RuntimeException exception) {
            log.warn("meal cache refresh skipped: date={} restaurant={} error={}",
                    date, restaurant.displayName(), exception.getClass().getSimpleName());
        }
    }

    private static LocalDate mondayOf(LocalDate date) {
        return date.with(DayOfWeek.MONDAY);
    }

    private record CacheKey(LocalDate date, MealRestaurant restaurant) {
    }
}
