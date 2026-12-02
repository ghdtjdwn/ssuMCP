package com.ssuai.domain.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.lms.dto.LmsMaterialTextResponse;
import com.ssuai.domain.lms.read.LmsMaterialReadException;
import com.ssuai.domain.lms.read.LmsMaterialReadService;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

class LmsMaterialReadMcpToolTests {

    private static final String SESSION_ID = "test-session-lms";
    private static final String CREDENTIAL = "credential-key";
    private static final Instant EXPIRES = Instant.parse("2026-12-02T15:00:00Z");

    private McpAuthHelper authHelper;
    private LmsMaterialReadService readService;
    private LmsMaterialReadMcpTool tool;

    @BeforeEach
    void setUp() {
        authHelper = mock(McpAuthHelper.class);
        readService = mock(LmsMaterialReadService.class);
        tool = new LmsMaterialReadMcpTool(readService, authHelper);
        when(authHelper.<Object>buildAuthRequired(any(), any())).thenReturn(
                McpPrivateToolResponse.authRequired(SESSION_ID, "LMS", "https://login.url", EXPIRES));
    }

    private void linked() {
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LMS))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(CREDENTIAL, SESSION_ID)));
    }

    @Test
    void missingContentIdIsRejectedBeforeAuthentication() {
        assertThatThrownBy(() -> tool.readLmsMaterial(SESSION_ID, " ", null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("content_id");
        verifyNoInteractions(authHelper, readService);
    }

    @Test
    void returnsAuthRequiredWithoutLmsLink() {
        when(authHelper.resolvePrincipal(null, McpProviderType.LMS)).thenReturn(Optional.empty());

        McpPrivateToolResponse<Object> response = tool.readLmsMaterial(null, "c1", null, null, null, null);

        assertThat(response.status()).isEqualTo("AUTH_REQUIRED");
        verify(readService, never()).read(any(), any(), any(), any(), any(), any());
    }

    @Test
    void returnsAuthRequiredWhenTheLmsSessionExpired() {
        linked();
        when(readService.read(CREDENTIAL, "c1", null, null, null, null)).thenThrow(new LmsSessionExpiredException());

        assertThat(tool.readLmsMaterial(SESSION_ID, "c1", null, null, null, null).status())
                .isEqualTo("AUTH_REQUIRED");
    }

    @Test
    void returnsTheTextPageForTheResolvedCredential() {
        linked();
        LmsMaterialTextResponse page = new LmsMaterialTextResponse("c1", 101L, "데이터베이스", "3주차", "정규화",
                "w3.pdf", "pdf", new LmsMaterialTextResponse.PageRange("페이지", 1, 2, 2), "[페이지 1/2]\n본문",
                0, 13, 13, 0, false, null, true, null);
        when(readService.read(CREDENTIAL, "c1", 101L, 50L, "cur", 2_000)).thenReturn(page);

        McpPrivateToolResponse<Object> response = tool.readLmsMaterial(SESSION_ID, " c1 ", 101L, 50L, "cur", 2_000);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.provider()).isEqualTo("LMS");
        assertThat(response.mcpSessionId()).isEqualTo(SESSION_ID);
        assertThat(response.data()).isSameAs(page);
    }

    @Test
    void refusalsBecomeNonErrorOutcomeEnvelopes() {
        linked();
        when(readService.read(CREDENTIAL, "video", null, null, null, null))
                .thenThrow(new LmsMaterialReadException(LmsMaterialReadException.Outcome.UNSUPPORTED_FORMAT));
        when(readService.read(CREDENTIAL, "busy", null, null, null, null))
                .thenThrow(new LmsMaterialReadException(LmsMaterialReadException.Outcome.BUSY));

        McpPrivateToolResponse<Object> unsupported = tool.readLmsMaterial(SESSION_ID, "video", null, null, null, null);
        McpPrivateToolResponse<Object> busy = tool.readLmsMaterial(SESSION_ID, "busy", null, null, null, null);

        assertThat(unsupported.status()).isEqualTo("UNSUPPORTED_FORMAT");
        assertThat(unsupported.code()).isEqualTo("UNSUPPORTED_FORMAT");
        assertThat(unsupported.retryable()).isFalse();
        assertThat(unsupported.userMessage()).contains("영상");
        assertThat(unsupported.developerMessage()).contains("prepare_lms_material_export");
        assertThat(unsupported.data()).isNull();
        assertThat(busy.status()).isEqualTo("BUSY");
        assertThat(busy.retryable()).isTrue();
    }

    @Test
    void upstreamFailuresUseTheLmsTaxonomy() {
        linked();
        when(readService.read(CREDENTIAL, "c1", null, null, null, null)).thenThrow(new LmsApiException("x", 502));
        when(readService.read(CREDENTIAL, "c2", null, null, null, null)).thenThrow(new ConnectorUnavailableException());

        McpPrivateToolResponse<Object> api = tool.readLmsMaterial(SESSION_ID, "c1", null, null, null, null);
        McpPrivateToolResponse<Object> connector = tool.readLmsMaterial(SESSION_ID, "c2", null, null, null, null);

        assertThat(api.status()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(api.retryable()).isTrue();
        assertThat(connector.status()).isEqualTo("UPSTREAM_UNAVAILABLE");
        assertThat(connector.retryable()).isTrue();
    }
}
