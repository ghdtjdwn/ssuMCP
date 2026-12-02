package com.ssuai.global.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class MetricCardinalityConfigTests {

    @Test
    void capsToolAndOperationValuesOnEveryUsageMeter() {
        MetricCardinalityConfig config = new MetricCardinalityConfig();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        registry.config().meterFilter(config.mcpToolTagCap()).meterFilter(config.connectorOperationTagCap());

        for (int i = 0; i < 150; i++) {
            registry.timer("mcp.tool.calls", "tool", "t" + i, "outcome", "ok").record(java.time.Duration.ofMillis(1));
            registry.counter("mcp.tool.results", "tool", "t" + i, "outcome", "ok").increment();
            registry.timer("connector.calls", "system", "meal", "operation", "o" + i).record(java.time.Duration.ofMillis(1));
            registry.counter("connector.results", "system", "meal", "operation", "o" + i, "outcome", "ok").increment();
            registry.counter("mcp.toolcall.event", "result", "r" + i).increment();
        }

        int cap = MetricCardinalityConfig.MAX_TAG_VALUES;
        assertThat(registry.find("mcp.tool.calls").meters()).hasSize(cap);
        assertThat(registry.find("mcp.tool.results").meters()).hasSize(cap);
        assertThat(registry.find("connector.calls").meters()).hasSize(cap);
        assertThat(registry.find("connector.results").meters()).hasSize(cap);
        assertThat(registry.find("mcp.toolcall.event").meters()).hasSize(150);
    }
}
