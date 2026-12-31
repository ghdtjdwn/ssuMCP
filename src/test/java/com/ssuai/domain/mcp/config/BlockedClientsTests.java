package com.ssuai.domain.mcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

class BlockedClientsTests {

    private final AtomicInteger runs = new AtomicInteger();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @Test
    void refusesBlockedClientsWithoutRunningTheTool() {
        for (String client : List.of("pickle", " Pickle ", "claude-code")) {
            assertThat(call(client)).contains("CLIENT_BLOCKED");
        }
        assertThat(runs).hasValue(0);
        assertThat(registry.get("mcp.tool.calls").tag("outcome", "refused").timer().count()).isEqualTo(3);
    }

    @Test
    void servesEveryOtherClient() {
        for (String client : List.of("ssuAgent", "Anthropic/ClaudeAI", "codex-mcp-client", "mcp-gateway")) {
            assertThat(call(client)).isEqualTo("ok");
        }
        assertThat(runs).hasValue(4);
    }

    private String call(String client) {
        McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
        when(exchange.getClientInfo()).thenReturn(new McpSchema.Implementation(client, "1.0"));
        McpServerFeatures.SyncToolSpecification tool = McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder().name("search_notices").description("test").build())
                .callHandler((ignored, request) -> {
                    runs.incrementAndGet();
                    return McpSchema.CallToolResult.builder()
                            .content(List.<McpSchema.Content>of(new McpSchema.TextContent("ok")))
                            .isError(false)
                            .build();
                })
                .build();
        McpSchema.CallToolResult result = McpServerConfig.wrapCallHandler(
                tool, null, new McpToolCallMetrics(registry), null).apply(exchange, null);
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }
}
