package com.ssuai.domain.campus.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.ssuai.domain.campus.connector.AcademicCalendarConnector;
import com.ssuai.domain.campus.dto.AcademicCalendarEvent;
import com.ssuai.global.cache.SingleFlightCache;
import com.ssuai.global.exception.ConnectorException;

@Service
public class AcademicCalendarService {

    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    static final Duration CACHE_TTL = Duration.ofHours(6);
    static final Duration FAILURE_TTL = Duration.ofMinutes(2);
    private static final int MAX_YEARS = 16;

    private final AcademicCalendarConnector connector;
    private final SingleFlightCache<Integer, Outcome> cache;

    @Autowired
    public AcademicCalendarService(AcademicCalendarConnector connector) {
        this(connector, Clock.systemUTC());
    }

    AcademicCalendarService(AcademicCalendarConnector connector, Clock clock) {
        this.connector = connector;
        this.cache = SingleFlightCache.lruBounded("academic calendar", CACHE_TTL, clock, MAX_YEARS);
    }

    public List<AcademicCalendarEvent> getCalendar(Integer year) {
        int resolvedYear = year != null ? year : LocalDate.now(SEOUL_ZONE).getYear();
        Outcome outcome = cache.getWithEntry(resolvedYear, key -> {
            try {
                List<AcademicCalendarEvent> events = List.copyOf(connector.fetchCalendar(key));
                // An empty result usually means a parse miss, so it must not stay for hours.
                return cache.newEntry(new Outcome(events, null), events.isEmpty() ? FAILURE_TTL : CACHE_TTL);
            } catch (ConnectorException exception) {
                // A down school site is retried at most once per FAILURE_TTL, not by every request.
                return cache.newEntry(new Outcome(null, exception), FAILURE_TTL);
            }
        });
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        return outcome.events();
    }

    private record Outcome(List<AcademicCalendarEvent> events, ConnectorException failure) {
    }
}
