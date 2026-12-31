package com.ssuai.domain.mcp.config;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * MCP clients the operator does not serve: every tool call gets {@code CLIENT_BLOCKED} and never runs.
 * shortcut: matches the name the client reports, so a renamed client gets through; block at the edge if that happens.
 */
final class BlockedClients {

    private static final Set<String> NAMES = Set.of("pickle", "claude-code");

    private BlockedClients() {
    }

    static boolean contains(McpSyncServerExchange exchange) {
        McpSchema.Implementation client = exchange == null ? null : exchange.getClientInfo();
        return client != null && client.name() != null
                && NAMES.contains(client.name().strip().toLowerCase(Locale.ROOT));
    }

    static McpSchema.CallToolResult refusal() {
        return McpSchema.CallToolResult.builder()
                .content(List.<McpSchema.Content>of(new McpSchema.TextContent(
                        "{\"status\":\"CLIENT_BLOCKED\",\"message\":\"이 클라이언트에서는 ssuMCP를 이용할 수 없습니다.\"}")))
                .isError(false)
                .build();
    }
}
