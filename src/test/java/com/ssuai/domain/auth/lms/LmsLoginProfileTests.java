package com.ssuai.domain.auth.lms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import com.ssuai.domain.lms.connector.LmsCanvasConnector;
import com.ssuai.global.access.AccessLog;

class LmsLoginProfileTests {

    private final LmsCookies cookies = new LmsCookies("xn_api_token=x");

    @SuppressWarnings("unchecked")
    private static LmsLoginProfile with(LmsCanvasConnector connector) {
        ObjectProvider<LmsCanvasConnector> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(connector);
        return new LmsLoginProfile(provider);
    }

    @Test
    void canvasNameBecomesTheProfileWithoutAMajor() {
        LmsCanvasConnector connector = mock(LmsCanvasConnector.class, CALLS_REAL_METHODS);
        when(connector.selfName(cookies)).thenReturn("김숭실");

        assertThat(with(connector).of(cookies)).isEqualTo(new AccessLog.Profile("김숭실", null));
    }

    @Test
    void canvasFailureGivesNoProfile() {
        LmsCanvasConnector connector = mock(LmsCanvasConnector.class, CALLS_REAL_METHODS);
        when(connector.selfName(cookies)).thenThrow(new IllegalStateException("canvas down"));

        assertThat(with(connector).of(cookies)).isNull();
    }

    @Test
    void noConnectorOrNoCookiesGivesNoProfile() {
        assertThat(with(null).of(cookies)).isNull();
        assertThat(with(mock(LmsCanvasConnector.class, CALLS_REAL_METHODS)).of(null)).isNull();
    }
}
