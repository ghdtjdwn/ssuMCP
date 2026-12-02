package com.ssuai.global.observability;

import static net.logstash.logback.argument.StructuredArguments.kv;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ssuai.global.kafka.ToolCallEvent;

/**
 * The per-call MCP audit line ({@code mcp.toolcall.audit}, ADR 0090/0104). Only the whitelisted
 * {@link ToolCallEvent} fields are written: never tool arguments, results, tokens or user ids.
 * The Kafka consumer writes it when {@code ssuai.kafka.enabled=true}; otherwise the MCP call
 * wrapper writes it directly.
 */
public final class ToolCallAuditLog {

    private static final Logger AUDIT_LOG = LoggerFactory.getLogger("mcp.toolcall.audit");

    private ToolCallAuditLog() {
    }

    public static void write(ToolCallEvent event) {
        AUDIT_LOG.info("mcp tool call event {} {} {} {} {}",
                kv("toolName", event.toolName()),
                kv("requestId", event.requestId()),
                kv("durationMs", event.durationMs()),
                kv("outcome", event.outcome()),
                kv("timestampEpochMs", event.timestampEpochMs()));
    }
}
