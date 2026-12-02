package com.ssuai.global.observability;

import java.util.Locale;

import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Login funnel: {@code auth.start} when a user opens a provider login, {@code auth.login} with
 * the result. Tags are enums only: provider saint|lms|library, channel web|mcp,
 * result success|failure.
 */
@Component
public class AuthMetrics {

    public enum Channel { WEB, MCP }

    private final MeterRegistry registry;

    public AuthMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void start(McpProviderType provider, Channel channel) {
        registry.counter("auth.start",
                "provider", tag(provider), "channel", tag(channel)).increment();
    }

    public void result(McpProviderType provider, Channel channel, boolean success) {
        registry.counter("auth.login",
                "provider", tag(provider), "channel", tag(channel),
                "result", success ? "success" : "failure").increment();
    }

    private static String tag(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}
