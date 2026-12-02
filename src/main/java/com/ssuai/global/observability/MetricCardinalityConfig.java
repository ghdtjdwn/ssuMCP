package com.ssuai.global.observability;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.micrometer.core.instrument.config.MeterFilter;

/**
 * Defensive caps on the two tags whose value sets come from code rather than an enum (tool name,
 * connector method). Today there are about 50 of each; a value past the cap is dropped instead
 * of creating new series.
 */
@Configuration(proxyBeanMethods = false)
class MetricCardinalityConfig {

    static final int MAX_TAG_VALUES = 100;

    @Bean
    MeterFilter mcpToolTagCap() {
        // "mcp.tool." covers mcp.tool.calls and mcp.tool.results (not mcp.toolcall.event).
        return MeterFilter.maximumAllowableTags("mcp.tool.", "tool", MAX_TAG_VALUES, MeterFilter.deny());
    }

    @Bean
    MeterFilter connectorOperationTagCap() {
        return MeterFilter.maximumAllowableTags(
                "connector.", "operation", MAX_TAG_VALUES, MeterFilter.deny());
    }
}
