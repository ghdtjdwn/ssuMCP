package com.ssuai.domain.mcp.tool;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.lms.connector.LmsUpstreamLimiter;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.LmsApiException;

/** Consistent, privacy-safe mapping for non-authentication LMS failures. */
final class LmsMcpToolResponse {

    private LmsMcpToolResponse() {
    }

    static <T> McpPrivateToolResponse<T> upstreamFailure(
            String mcpSessionId, LmsApiException exception) {
        int statusCode = exception.getStatusCode();
        boolean retryable = statusCode == 408
                || statusCode == 425
                || statusCode == 429
                || statusCode >= 500;
        String code = retryable ? "UPSTREAM_UNAVAILABLE" : "UPSTREAM_PROTOCOL_CHANGED";
        return McpPrivateToolResponse.outcome(
                code,
                mcpSessionId,
                McpProviderType.LMS.name(),
                null,
                "LMS 서버에서 요청한 정보를 가져오지 못했어요. 잠시 후 다시 시도해 주세요.",
                code + ". LMS request failed.",
                retryable);
    }

    /**
     * Too many LMS requests: our own pacing (ADR 0105, a few seconds is enough) or the school's LMS
     * answering 429. Same closed status, different messages so the client knows which.
     */
    static <T> McpPrivateToolResponse<T> rateLimited(String mcpSessionId, ConnectorRateLimitedException exception) {
        long seconds = exception.getRetryAfter() == null ? 1
                : Math.max(1, (exception.getRetryAfter().toMillis() + 999) / 1000); // round up
        boolean local = exception instanceof LmsUpstreamLimiter.LmsUpstreamThrottledException;
        return McpPrivateToolResponse.outcome(
                "RATE_LIMITED",
                mcpSessionId,
                McpProviderType.LMS.name(),
                null,
                local ? "요청이 잠깐 몰렸어요. " + seconds + "초 뒤에 다시 시도해 주세요."
                        : "학교 LMS가 요청을 잠시 제한했어요. " + seconds + "초 뒤에 다시 시도해 주세요.",
                local ? "RATE_LIMITED (server pacing). This server paces LMS requests per user; the LMS itself "
                        + "is fine. Retry the same call after " + seconds + " s."
                        : "RATE_LIMITED (LMS upstream 429). The school's LMS asked to slow down; retry after "
                        + seconds + " s and avoid repeated calls.",
                true);
    }
}
