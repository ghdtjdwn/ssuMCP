package com.ssuai.domain.mcp.config;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * Records every MCP tool call twice: latency in the {@code mcp.tool.calls} timer, keyed by tool
 * and outcome only (each combination costs ~10 series with buckets), and the detailed breakdown in
 * the {@code mcp.tool.results} counter (1 series per combination). Every tag value comes from a
 * closed set: the registered tool name, {@link #OUTCOMES}, {@link #STATUSES} and {@link #CLIENTS}.
 */
@Component
class McpToolCallMetrics {

    static final String METRIC = "mcp.tool.calls";
    static final String RESULTS = "mcp.tool.results";

    static final Set<String> OUTCOMES = Set.of("ok", "refused", "error");

    /**
     * Top-level {@code status}/{@code code} values the tools return today, plus the
     * {@code read_lms_material} and LMS course-work (ADR 0105) outcomes. NONE = the result has no envelope status (public data
     * tools); ERROR = the call failed with {@code isError=true} or an exception.
     */
    static final Set<String> STATUSES = Set.of(
            "OK", "NONE", "ERROR", "OTHER",
            "LOGIN_STARTED", "AUTH_REQUIRED", "NO_SESSION", "INVALID_SESSION", "SESSION_MISMATCH",
            "UPSTREAM_UNAVAILABLE", "UPSTREAM_PROTOCOL_CHANGED", "UPSTREAM_SESSION_EXPIRED", "RATE_LIMITED",
            "NO_PENDING_ACTION", "ACTION_CONFLICT", "EXECUTION_PENDING",
            "MATERIAL_NOT_AVAILABLE", "UNSUPPORTED_FORMAT", "FILE_TOO_LARGE", "MATERIAL_UNREADABLE",
            "EXTRACTION_TIMEOUT", "TEMPORARILY_DISABLED", "BUSY", "TEMPORARY_FAILURE",
            "NOT_FOUND", "LMS_API_UNAVAILABLE", "TOO_LARGE", "CLIENT_BLOCKED");

    static final Set<String> CLIENTS = Set.of("ssuagent", "claude", "chatgpt", "cursor", "other", "unknown");

    private static final Set<String> SUCCESS_STATUSES = Set.of("OK", "NONE", "LOGIN_STARTED");
    // The envelopes put status/code first; only this prefix of a result is ever parsed.
    static final int MAX_SCAN_CHARS = 64 * 1024;
    private static final JsonFactory JSON = new JsonFactory();
    private static final Pattern ENVELOPE_TOKEN = Pattern.compile("[A-Z][A-Z0-9_]*");

    private final MeterRegistry registry;

    McpToolCallMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** The classification both the metrics and the access event use. */
    record Result(String outcome, String status, String client) {
    }

    Result record(String tool, McpSyncServerExchange exchange, McpSchema.CallToolResult result, long elapsedNanos) {
        String status = status(result);
        String outcome = "ERROR".equals(status) ? "error" : SUCCESS_STATUSES.contains(status) ? "ok" : "refused";
        String client = client(exchange);
        Timer.builder(METRIC)
                .description("MCP tool call latency by tool and outcome")
                .tag("tool", tool)
                .tag("outcome", outcome)
                .register(registry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
        Counter.builder(RESULTS)
                .description("MCP tool calls by tool, outcome, envelope status and client kind")
                .tag("tool", tool)
                .tag("outcome", outcome)
                .tag("status", status)
                .tag("client", client)
                .register(registry)
                .increment();
        return new Result(outcome, status, client);
    }

    /** A null result means the handler threw. */
    static String status(McpSchema.CallToolResult result) {
        if (result == null || Boolean.TRUE.equals(result.isError())) {
            return "ERROR";
        }
        List<McpSchema.Content> content = result.content();
        if (content == null || content.isEmpty() || !(content.get(0) instanceof McpSchema.TextContent text)) {
            return "NONE";
        }
        String value = envelopeStatus(text.text());
        // A domain field that happens to be named status/code (get_notice_detail's "진행", "") is not
        // an envelope: envelope codes are always UPPER_SNAKE tokens.
        if (value == null || !ENVELOPE_TOKEN.matcher(value).matches()) {
            return "NONE";
        }
        return STATUSES.contains(value) ? value : "OTHER";
    }

    /**
     * First top-level string {@code status} or {@code code}, or null. Only the first 64K chars are
     * parsed, so the cost is bounded whatever the result size; a status after them is not seen.
     */
    static String envelopeStatus(String json) {
        if (json == null || json.isEmpty() || json.charAt(0) != '{') {
            return null;
        }
        String prefix = json.length() > MAX_SCAN_CHARS ? json.substring(0, MAX_SCAN_CHARS) : json;
        try (JsonParser parser = JSON.createParser(prefix)) {
            parser.nextToken();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (value == JsonToken.VALUE_STRING && ("status".equals(field) || "code".equals(field))) {
                    return parser.getText();
                }
                parser.skipChildren();
            }
        } catch (IOException | RuntimeException ignored) {
            // Not JSON (plain text result), or cut off before a status: no envelope status.
        }
        return null;
    }

    static String client(McpSyncServerExchange exchange) {
        McpSchema.Implementation info = exchange == null ? null : exchange.getClientInfo();
        String name = info == null || info.name() == null ? "" : info.name().toLowerCase(Locale.ROOT);
        if (name.isBlank()) {
            return "unknown";
        }
        if (name.contains("ssuagent") || name.contains("ssu-agent") || name.contains("ssu_agent")) {
            return "ssuagent";
        }
        if (name.contains("claude")) {
            return "claude";
        }
        if (name.contains("openai") || name.contains("chatgpt")) {
            return "chatgpt";
        }
        if (name.contains("cursor")) {
            return "cursor";
        }
        return "other";
    }
}
