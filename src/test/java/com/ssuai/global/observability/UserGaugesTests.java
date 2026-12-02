package com.ssuai.global.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class UserGaugesTests {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private boolean failing;
    private int queries;
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class, invocation -> {
        queries++;
        if (failing) {
            throw new QueryTimeoutException("timeout");
        }
        return invocation.getArgument(0, String.class).contains("where") ? 3L : 12L;
    });
    private final UserGauges gauges = new UserGauges(
            jdbcTemplate, Clock.fixed(Instant.parse("2026-12-02T03:00:00Z"), ZoneOffset.UTC), registry);

    @Test
    void scrapesReadCachedValuesAndAFailedRefreshPublishesNaN() {
        assertThat(value("ssuai.users.registered")).isNaN();

        gauges.refresh();
        assertThat(queries).isEqualTo(3);

        assertThat(value("ssuai.users.registered")).isEqualTo(12.0);
        assertThat(value("ssuai.users.login.today")).isEqualTo(3.0);
        assertThat(value("mcp.sessions.active")).isEqualTo(3.0);

        failing = true;
        gauges.refresh();

        assertThat(value("ssuai.users.registered")).isNaN();
        assertThat(value("ssuai.users.login.today")).isNaN();
        assertThat(value("mcp.sessions.active")).isNaN();
    }

    @Test
    void readingTheGaugesNeverQueries() {
        value("ssuai.users.registered");
        value("ssuai.users.login.today");
        value("mcp.sessions.active");
        assertThat(queries).isZero();
    }

    private double value(String name) {
        return registry.get(name).gauge().value();
    }
}
