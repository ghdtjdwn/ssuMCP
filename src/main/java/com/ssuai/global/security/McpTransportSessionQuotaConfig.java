package com.ssuai.global.security;

import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
class McpTransportSessionQuotaConfig {

    private final McpTransportSessionLedger ledger;

    McpTransportSessionQuotaConfig(
            RateLimitProperties properties,
            // The same timeout the transport uses to drop an idle session (McpServerConfig).
            @Value("${ssuai.mcp.transport.session-idle-timeout:24h}") Duration sessionIdleTimeout,
            MeterRegistry meterRegistry) {
        this.ledger = new McpTransportSessionLedger(properties.getMcpSessionsPerIp(), sessionIdleTimeout);
        Gauge.builder("mcp.transport.sessions", ledger, McpTransportSessionLedger::size)
                .description("Live MCP transport sessions as seen by the quota filter")
                .register(meterRegistry);
    }

    @Bean
    FilterRegistrationBean<McpTransportSessionQuotaFilter> mcpTransportSessionQuotaFilterRegistration(
            RateLimitProperties properties, ObjectMapper objectMapper) {
        FilterRegistrationBean<McpTransportSessionQuotaFilter> registration = new FilterRegistrationBean<>(
                new McpTransportSessionQuotaFilter(ledger, objectMapper, properties.getTrustedProxyCount()));
        registration.addUrlPatterns("/mcp");
        // Just after RateLimitFilter (HIGHEST_PRECEDENCE + 120): a flood is rate limited first.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 125);
        return registration;
    }

    /** Keeps the gauge honest between new sessions; the cap itself sweeps when it is reached. */
    @Scheduled(fixedDelay = 600_000)
    public void sweepIdleSessions() {
        ledger.sweep();
    }
}
