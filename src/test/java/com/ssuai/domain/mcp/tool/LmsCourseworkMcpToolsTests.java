package com.ssuai.domain.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AnnouncementsResponse;
import com.ssuai.domain.lms.read.LmsCourseworkException;
import com.ssuai.domain.lms.read.LmsCourseworkException.Outcome;
import com.ssuai.domain.lms.read.LmsCourseworkService;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

class LmsCourseworkMcpToolsTests {

    private static final String SESSION_ID = "test-session-lms";
    private static final String CREDENTIAL = "credential-key";
    private static final Instant EXPIRES = Instant.parse("2026-12-02T15:00:00Z");

    private McpAuthHelper authHelper;
    private LmsCourseworkService service;
    private LmsCourseworkMcpTools tools;

    @BeforeEach
    void setUp() {
        authHelper = mock(McpAuthHelper.class);
        service = mock(LmsCourseworkService.class);
        tools = new LmsCourseworkMcpTools(service, authHelper);
        when(authHelper.<Object>buildAuthRequired(any(), any())).thenReturn(
                McpPrivateToolResponse.authRequired(SESSION_ID, "LMS", "https://login.url", EXPIRES));
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LMS))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(CREDENTIAL, SESSION_ID)));
    }

    @Test
    void requiredIdsAreCheckedBeforeAuthentication() {
        assertThatThrownBy(() -> tools.readLmsAssignment(SESSION_ID, 1L, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("assignment_id");
        assertThatThrownBy(() -> tools.readLmsAnnouncement(SESSION_ID, null, 2L, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("course_id");
        assertThatThrownBy(() -> tools.readLmsSyllabus(SESSION_ID, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("course_id");
        verifyNoInteractions(authHelper, service);
    }

    @Test
    void withoutAnLmsLinkTheCallerIsAskedToLogIn() {
        when(authHelper.resolvePrincipal(null, McpProviderType.LMS)).thenReturn(Optional.empty());

        assertThat(tools.getLmsCourseAssignments(null, null, null, null, null).status()).isEqualTo("AUTH_REQUIRED");
        verifyNoInteractions(service);
    }

    @Test
    void okCarriesTheServiceResultForTheResolvedCredential() {
        AnnouncementsResponse data = new AnnouncementsResponse(50L, 30, List.of(), Instant.EPOCH);
        when(service.listAnnouncements(CREDENTIAL, List.of(1L), null, null, null)).thenReturn(data);

        McpPrivateToolResponse<Object> response = tools.getLmsAnnouncements(SESSION_ID, List.of(1L), null, null, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data()).isSameAs(data);
    }

    @Test
    void failuresBecomeClosedOutcomes() {
        when(service.readSyllabus(CREDENTIAL, 1L, null, null, null)).thenThrow(new LmsSessionExpiredException());
        when(service.readSyllabus(CREDENTIAL, 2L, null, null, null))
                .thenThrow(new LmsCourseworkException(Outcome.LMS_API_UNAVAILABLE));
        when(service.readSyllabus(CREDENTIAL, 3L, null, null, null))
                .thenThrow(new ConnectorRateLimitedException(Duration.ofSeconds(2), null));
        when(service.readSyllabus(CREDENTIAL, 4L, null, null, null)).thenThrow(new ConnectorUnavailableException());
        when(service.readSyllabus(CREDENTIAL, 5L, null, null, null))
                .thenThrow(new LmsCourseworkException(Outcome.NOT_FOUND));
        when(service.readSyllabus(CREDENTIAL, 6L, null, null, null)).thenThrow(new LmsApiException("changed", 500));

        assertThat(tools.readLmsSyllabus(SESSION_ID, 1L, null, null, null).status()).isEqualTo("AUTH_REQUIRED");
        McpPrivateToolResponse<Object> unavailable = tools.readLmsSyllabus(SESSION_ID, 2L, null, null, null);
        assertThat(unavailable.status()).isEqualTo("LMS_API_UNAVAILABLE");
        assertThat(unavailable.retryable()).isFalse();
        McpPrivateToolResponse<Object> limited = tools.readLmsSyllabus(SESSION_ID, 3L, null, null, null);
        assertThat(limited.status()).isEqualTo("RATE_LIMITED");
        assertThat(limited.retryable()).isTrue();
        assertThat(limited.userMessage()).contains("2초");
        assertThat(tools.readLmsSyllabus(SESSION_ID, 4L, null, null, null).status()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(tools.readLmsSyllabus(SESSION_ID, 5L, null, null, null).status()).isEqualTo("NOT_FOUND");
        assertThat(tools.readLmsSyllabus(SESSION_ID, 6L, null, null, null).status()).isNotEqualTo("OK");
    }

    @Test
    void ourOwnPacingIsToldApartFromTheSchoolsRateLimit() {
        com.ssuai.domain.lms.connector.LmsUpstreamLimiter limiter = new com.ssuai.domain.lms.connector.LmsUpstreamLimiter();
        limiter.setPerUserBurst(1);
        limiter.setPerUserPerSecond(0.5);
        limiter.setMaxWait(Duration.ZERO);
        limiter.acquire("o");
        RuntimeException local = org.assertj.core.api.Assertions.catchThrowableOfType(
                ConnectorRateLimitedException.class, () -> limiter.acquire("o"));
        when(service.readSyllabus(CREDENTIAL, 7L, null, null, null)).thenThrow(local);
        when(service.readSyllabus(CREDENTIAL, 8L, null, null, null))
                .thenThrow(new ConnectorRateLimitedException(Duration.ofSeconds(30), null));

        McpPrivateToolResponse<Object> ours = tools.readLmsSyllabus(SESSION_ID, 7L, null, null, null);
        McpPrivateToolResponse<Object> school = tools.readLmsSyllabus(SESSION_ID, 8L, null, null, null);

        assertThat(ours.status()).isEqualTo("RATE_LIMITED");
        assertThat(school.status()).isEqualTo("RATE_LIMITED");
        assertThat(ours.developerMessage()).contains("server pacing").contains("2 s");
        assertThat(school.developerMessage()).contains("LMS upstream 429").contains("30 s");
        assertThat(ours.userMessage()).isNotEqualTo(school.userMessage());
    }
}
