package com.ssuai.domain.saint.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.auth.saint.SaintSessionStore;
import com.ssuai.domain.auth.saint.SaintSessionStore.SaintProviderSession;
import com.ssuai.domain.saint.connector.SaintChapelConnector;
import com.ssuai.global.exception.UnauthorizedException;

class SaintChapelServiceTests {

    private final SaintChapelConnector connector = mock(SaintChapelConnector.class);
    private final SaintSessionStore sessionStore = mock(SaintSessionStore.class);
    private final SaintReadCache cache =
            new SaintReadCache(sessionStore, Duration.ofMinutes(10), Clock.systemUTC());
    private final SaintChapelService service = new SaintChapelService(connector, cache);

    {
        when(sessionStore.has(any())).thenReturn(true);
    }

    @Test
    void normalizesSemesterBeforeDelegating() {
        PortalCookies cookies = new PortalCookies("session-json");
        when(sessionStore.withSession(eq("20241234"), any())).thenAnswer(invocation -> {
            Function<SaintProviderSession, ?> operation = invocation.getArgument(1);
            return operation.apply(new SaintProviderSession("20241234", cookies, 1L));
        });

        service.fetchChapelInfo("20241234", 2025, "two");

        verify(connector).fetchChapelInfo("20241234", cookies, 2025, "2학기");
    }

    @Test
    void invalidSemesterFailsBeforeAccessingSession() {
        assertThatThrownBy(() -> service.fetchChapelInfo("20241234", 2025, "spring"))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(sessionStore, connector);
    }

    @Test
    void blankStudentIdRaisesUnauthorized() {
        assertThatThrownBy(() -> service.fetchChapelInfo(" ", null, null))
                .isInstanceOf(UnauthorizedException.class);

        verifyNoInteractions(sessionStore, connector);
    }
}
