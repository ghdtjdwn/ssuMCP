package com.ssuai.global.observability;

import java.util.Locale;

import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.global.access.AccessIdentity;
import com.ssuai.global.access.AccessLog;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Login funnel: {@code auth.start} when a user opens a provider login, {@code auth.login} with
 * the result. Tags are enums only: provider saint|lms|library, channel web|mcp,
 * result success|failure. Each result also writes a {@code login} access event (ADR 0107). A
 * successful u-SAINT or LMS login (SmartID-verified) stores the student id on the MCP session so the
 * session's later tool calls name the same person. A library login id is typed by the user and not
 * verified, so it never sets or changes who the session belongs to. The student id is never a metric tag.
 */
@Component
public class AuthMetrics {

    public enum Channel { WEB, MCP }

    private final MeterRegistry registry;
    private final AccessLog accessLog;
    private final AccessIdentity accessIdentity;

    public AuthMetrics(MeterRegistry registry, AccessLog accessLog, AccessIdentity accessIdentity) {
        this.registry = registry;
        this.accessLog = accessLog;
        this.accessIdentity = accessIdentity;
    }

    public void start(McpProviderType provider, Channel channel) {
        registry.counter("auth.start",
                "provider", tag(provider), "channel", tag(channel)).increment();
    }

    public void result(McpProviderType provider, Channel channel, boolean success) {
        result(provider, channel, success, null, null);
    }

    /**
     * @param studentId    the identity the provider confirmed (success only), else null
     * @param mcpSessionId the MCP auth session the login linked (MCP success only), else null
     */
    public void result(McpProviderType provider, Channel channel, boolean success, String studentId,
            String mcpSessionId) {
        result(provider, channel, success, studentId, mcpSessionId, null);
    }

    /** As above, with the profile the provider returned; it goes only to the private access table. */
    public void result(McpProviderType provider, Channel channel, boolean success, String studentId,
            String mcpSessionId, AccessLog.Profile profile) {
        registry.counter("auth.login",
                "provider", tag(provider), "channel", tag(channel),
                "result", success ? "success" : "failure").increment();
        String verified = success && provider != McpProviderType.LIBRARY ? studentId : null;
        if (verified != null && mcpSessionId != null) {
            accessIdentity.linkMcpSession(mcpSessionId, verified);
        }
        // A library login is attributed to whoever the request or session already identifies.
        accessLog.login(provider.name(), channel == Channel.WEB ? AccessLog.Channel.WEB : AccessLog.Channel.MCP,
                success, verified, verified != null ? profile : null);
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
