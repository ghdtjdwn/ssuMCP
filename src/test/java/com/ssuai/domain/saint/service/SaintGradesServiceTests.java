package com.ssuai.domain.saint.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.auth.saint.SaintSessionStore;
import com.ssuai.domain.auth.saint.SaintSessionStore.SaintProviderSession;
import com.ssuai.domain.saint.connector.SaintGradesConnector;
import com.ssuai.domain.saint.dto.GpaSummary;
import com.ssuai.domain.saint.dto.GradesResponse;
import com.ssuai.domain.saint.dto.TermGpa;
import com.ssuai.global.exception.SaintSessionExpiredException;
import com.ssuai.global.exception.UnauthorizedException;

class SaintGradesServiceTests {

    private final SaintGradesConnector connector = mock(SaintGradesConnector.class);
    private final SaintSessionStore sessionStore = mock(SaintSessionStore.class);
    private final SaintReadCache cache =
            new SaintReadCache(sessionStore, Duration.ofMinutes(10), Clock.systemUTC());
    private final SaintGradesService service = new SaintGradesService(connector, cache);

    {
        when(sessionStore.has(any())).thenReturn(true);
    }

    @Test
    void happyPathReadsCookiesAndDelegatesToConnector() {
        PortalCookies cookies = new PortalCookies("MYSAPSSO2=abc");
        GpaSummary summary = new GpaSummary(75.0d, 75.0d, 262.5d, 3.5d, 85.0d, 12.0d);
        GradesResponse stub = new GradesResponse(
                List.of(new TermGpa(2026, "1학기", 18.0d, 18.0d, 3.0d, 3.5d, 63.0d, 85.0d,
                        "50/100", "60/100", false, false, false)),
                summary, summary, Map.of());
        stubSession("20241234", cookies);
        when(connector.fetchGrades("20241234", cookies)).thenReturn(stub);

        GradesResponse result = service.fetchGrades("20241234");

        assertThat(result).isSameAs(stub);
        verify(connector).fetchGrades("20241234", cookies);
    }

    @Test
    void missingCookiesRaiseSaintSessionExpired() {
        when(sessionStore.withSession(eq("20241234"), any()))
                .thenThrow(new SaintSessionExpiredException());

        assertThatThrownBy(() -> service.fetchGrades("20241234"))
                .isInstanceOf(SaintSessionExpiredException.class);

        verify(connector, never()).fetchGrades(any(), any());
    }

    @Test
    void connectorMayItselfRaiseSaintSessionExpiredAndItPropagates() {
        PortalCookies cookies = new PortalCookies("MYSAPSSO2=stale");
        stubSession("20241234", cookies);
        when(connector.fetchGrades(eq("20241234"), any()))
                .thenThrow(new SaintSessionExpiredException("upstream gate"));

        assertThatThrownBy(() -> service.fetchGrades("20241234"))
                .isInstanceOf(SaintSessionExpiredException.class);
    }

    @Test
    void blankStudentIdRaisesUnauthorizedBeforeTouchingStore() {
        assertThatThrownBy(() -> service.fetchGrades(null))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> service.fetchGrades(""))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> service.fetchGrades("   "))
                .isInstanceOf(UnauthorizedException.class);

        verifyNoInteractions(sessionStore, connector);
    }

    private void stubSession(String sessionKey, PortalCookies cookies) {
        when(sessionStore.withSession(eq(sessionKey), any())).thenAnswer(invocation -> {
            Function<SaintProviderSession, ?> operation = invocation.getArgument(1);
            return operation.apply(new SaintProviderSession(sessionKey, cookies, 1L));
        });
    }
}
