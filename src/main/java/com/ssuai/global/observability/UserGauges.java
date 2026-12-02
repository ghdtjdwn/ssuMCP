package com.ssuai.global.observability;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * User and session counts as gauges, refreshed from the database every 5 minutes. A scrape only
 * reads the cached values; it never queries. NaN until the first refresh and after a failed one,
 * so a stale count is never shown as current.
 */
@Component
public class UserGauges {

    private static final Logger log = LoggerFactory.getLogger(UserGauges.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    // The refresh shares the default scheduler thread; a stuck query must not hold it for long.
    static final int QUERY_TIMEOUT_SECONDS = 5;

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private volatile double registered = Double.NaN;
    private volatile double loggedInToday = Double.NaN;
    private volatile double activeSessions = Double.NaN;

    @Autowired
    public UserGauges(DataSource dataSource, Clock clock, MeterRegistry registry) {
        this(timeoutTemplate(dataSource), clock, registry);
    }

    UserGauges(JdbcTemplate jdbcTemplate, Clock clock, MeterRegistry registry) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        Gauge.builder("ssuai.users.registered", this, gauges -> gauges.registered)
                .description("Students who have signed in to the web app")
                .register(registry);
        Gauge.builder("ssuai.users.login.today", this, gauges -> gauges.loggedInToday)
                .description("Students whose last web sign-in is today (KST)")
                .register(registry);
        Gauge.builder("mcp.sessions.active", this, gauges -> gauges.activeSessions)
                .description("MCP auth sessions that have not expired")
                .register(registry);
    }

    @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT5M")
    public void refresh() {
        try {
            Timestamp now = Timestamp.from(clock.instant());
            Timestamp kstMidnight = Timestamp.from(LocalDate.now(clock.withZone(KST)).atStartOfDay(KST).toInstant());
            double newRegistered = count("select count(*) from students");
            double newLoggedInToday = count("select count(*) from students where last_login_at >= ?", kstMidnight);
            double newActiveSessions = count("select count(*) from mcp_sessions where expires_at > ?", now);
            registered = newRegistered;
            loggedInToday = newLoggedInToday;
            activeSessions = newActiveSessions;
        } catch (RuntimeException exception) {
            registered = Double.NaN;
            loggedInToday = Double.NaN;
            activeSessions = Double.NaN;
            log.warn("user gauge refresh failed: {}", exception.getClass().getSimpleName());
        }
    }

    private static JdbcTemplate timeoutTemplate(DataSource dataSource) {
        JdbcTemplate template = new JdbcTemplate(dataSource);
        template.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        return template;
    }

    private double count(String sql, Object... args) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }
}
