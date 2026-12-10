package com.ssuai.domain.mcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.mcp.McpSessionResolver;
import com.ssuai.domain.lms.read.LmsCourseworkException;
import com.ssuai.domain.lms.read.LmsMaterialReadException;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

class McpToolCallMetricsTests {

    @Test
    void readsTopLevelStatusOrCodeAndBucketsUnknownValues() {
        assertThat(McpToolCallMetrics.status(text("{\"status\":\"AUTH_REQUIRED\",\"provider\":\"SAINT\"}")))
                .isEqualTo("AUTH_REQUIRED");
        assertThat(McpToolCallMetrics.status(text("{\"code\":\"RATE_LIMITED\",\"data\":null}")))
                .isEqualTo("RATE_LIMITED");
        assertThat(McpToolCallMetrics.status(text("{\"data\":{\"status\":\"OK\"},\"status\":\"OK\"}")))
                .isEqualTo("OK");
        assertThat(McpToolCallMetrics.status(text("{\"status\":\"SOMETHING_NEW\"}"))).isEqualTo("OTHER");
        // Not envelope-shaped: a domain field named status, e.g. get_notice_detail's notice state.
        assertThat(McpToolCallMetrics.status(text("{\"status\":\"student 20231234\"}"))).isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(text(
                "{\"title\":\"공지\",\"link\":\"https://x\",\"date\":\"2026.12.01\",\"status\":\"진행\"}")))
                .isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(text("{\"title\":\"공지\",\"status\":\"\"}"))).isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(text("{\"menus\":[{\"name\":\"rice\"}]}"))).isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(text("plain text result"))).isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(text("{\"status\":"))).isEqualTo("NONE");
        assertThat(McpToolCallMetrics.status(result("{\"status\":\"OK\"}", true))).isEqualTo("ERROR");
        assertThat(McpToolCallMetrics.status(null)).isEqualTo("ERROR");
    }

    @Test
    void knowsEveryEnumBackedEnvelopeCode() {
        for (LmsMaterialReadException.Outcome outcome : LmsMaterialReadException.Outcome.values()) {
            assertThat(McpToolCallMetrics.STATUSES).contains(outcome.name());
        }
        for (LmsCourseworkException.Outcome outcome : LmsCourseworkException.Outcome.values()) {
            assertThat(McpToolCallMetrics.STATUSES).contains(outcome.name());
        }
        for (McpSessionResolver.Code code : McpSessionResolver.Code.values()) {
            assertThat(McpToolCallMetrics.STATUSES).contains(code.name());
        }
    }

    @Test
    void parsesOnlyABoundedPrefix() {
        String huge = "x".repeat(5 * 1024 * 1024);
        assertThat(McpToolCallMetrics.status(text("{\"status\":\"OK\",\"blob\":\"" + huge + "\"}")))
                .isEqualTo("OK");
        // A status after the 64K prefix is not seen, and the 5 MB value is never scanned to its end.
        long start = System.nanoTime();
        assertThat(McpToolCallMetrics.status(text("{\"blob\":\"" + huge + "\",\"status\":\"OK\"}")))
                .isEqualTo("NONE");
        assertThat(System.nanoTime() - start).isLessThan(500_000_000L);
        assertThat(McpToolCallMetrics.envelopeStatus("{\"a\":" + "[".repeat(200_000))).isNull();
    }

    @Test
    void bucketsClientNames() {
        assertThat(McpToolCallMetrics.client(exchange("ssuAgent"))).isEqualTo("ssuagent");
        assertThat(McpToolCallMetrics.client(exchange("claude-ai"))).isEqualTo("claude");
        assertThat(McpToolCallMetrics.client(exchange("claude-code"))).isEqualTo("claude");
        assertThat(McpToolCallMetrics.client(exchange("openai-mcp"))).isEqualTo("chatgpt");
        assertThat(McpToolCallMetrics.client(exchange("cursor-vscode"))).isEqualTo("cursor");
        assertThat(McpToolCallMetrics.client(exchange("fastmcp"))).isEqualTo("other");
        assertThat(McpToolCallMetrics.client(exchange(" "))).isEqualTo("unknown");
        assertThat(McpToolCallMetrics.client(mock(McpSyncServerExchange.class))).isEqualTo("unknown");
        assertThat(McpToolCallMetrics.client(null)).isEqualTo("unknown");
    }

    @Test
    void everyTagValueStaysInsideItsClosedSet() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        McpToolCallMetrics metrics = new McpToolCallMetrics(registry);
        List<String> payloads = List.of(
                "{\"status\":\"OK\"}", "{\"status\":\"AUTH_REQUIRED\"}", "{\"code\":\"BUSY\"}",
                "{\"status\":\"" + "A".repeat(500) + "\"}", "{\"status\":\"20231234\"}", "not json", "");
        List<String> clients = List.of("ssuAgent", "Claude Desktop", "ChatGPT", "cursor", "PlayMCP", "", "x".repeat(300));
        for (String payload : payloads) {
            for (String client : clients) {
                metrics.record("get_my_schedule", exchange(client), text(payload), 1_000_000L);
                metrics.record("get_my_schedule", exchange(client), result(payload, true), 1_000_000L);
            }
            metrics.record("get_my_schedule", null, null, 1_000_000L);
        }

        Collection<Meter> timers = registry.find(McpToolCallMetrics.METRIC).meters();
        assertThat(timers).isNotEmpty();
        for (Meter meter : timers) {
            assertThat(meter.getId().getTags()).extracting(tag -> tag.getKey())
                    .containsExactlyInAnyOrder("tool", "outcome");
            assertThat(McpToolCallMetrics.OUTCOMES).contains(meter.getId().getTag("outcome"));
        }
        Collection<Meter> meters = registry.find(McpToolCallMetrics.RESULTS).meters();
        assertThat(meters).isNotEmpty();
        for (Meter meter : meters) {
            Meter.Id id = meter.getId();
            assertThat(id.getTags()).extracting(tag -> tag.getKey())
                    .containsExactlyInAnyOrder("tool", "outcome", "status", "client");
            assertThat(McpToolCallMetrics.OUTCOMES).contains(id.getTag("outcome"));
            assertThat(McpToolCallMetrics.STATUSES).contains(id.getTag("status"));
            assertThat(McpToolCallMetrics.CLIENTS).contains(id.getTag("client"));
        }
    }

    private static McpSyncServerExchange exchange(String clientName) {
        McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
        when(exchange.getClientInfo()).thenReturn(new McpSchema.Implementation(clientName, "1.0"));
        return exchange;
    }

    private static McpSchema.CallToolResult text(String text) {
        return result(text, false);
    }

    private static McpSchema.CallToolResult result(String text, boolean isError) {
        return McpSchema.CallToolResult.builder()
                .content(List.<McpSchema.Content>of(new McpSchema.TextContent(text)))
                .isError(isError)
                .build();
    }
}
