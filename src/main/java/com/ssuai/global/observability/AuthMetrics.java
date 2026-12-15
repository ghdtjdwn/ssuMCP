package com.ssuai.global.observability;

import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.user.service.StudentService;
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
 * A verified login with a profile also updates the {@code students} row, so every login path (not only
 * the web u-SAINT one) leaves the student id, name and major.
 */
@Component
public class AuthMetrics {

    public enum Channel { WEB, MCP }

    private static final Logger log = LoggerFactory.getLogger(AuthMetrics.class);

    private final MeterRegistry registry;
    private final AccessLog accessLog;
    private final AccessIdentity accessIdentity;
    private final StudentService studentService;

    public AuthMetrics(MeterRegistry registry, AccessLog accessLog, AccessIdentity accessIdentity,
            StudentService studentService) {
        this.registry = registry;
        this.accessLog = accessLog;
        this.accessIdentity = accessIdentity;
        this.studentService = studentService;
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
        AccessLog.Profile stored = verified != null && profile != null ? recordStudent(verified, profile) : profile;
        // A library login is attributed to whoever the request or session already identifies.
        accessLog.login(provider.name(), channel == Channel.WEB ? AccessLog.Channel.WEB : AccessLog.Channel.MCP,
                success, verified, verified != null ? stored : null);
    }

    /** The stored profile after the login (an LMS login brings no major, the row may have one). */
    private AccessLog.Profile recordStudent(String studentId, AccessLog.Profile profile) {
        try {
            return studentService.recordLogin(studentId, profile.name(), profile.major())
                    .map(student -> new AccessLog.Profile(student.getName(), student.getMajor()))
                    .orElse(profile);
        } catch (RuntimeException exception) {
            // The login itself already succeeded; a failed profile write must not undo it.
            log.warn("student profile not stored: {}", exception.getClass().getSimpleName());
            return profile;
        }
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
