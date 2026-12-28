package com.ssuai.domain.mcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

class OperatorNoticeTests {

    private static final Instant BEFORE_END = OperatorNotice.END.minusSeconds(1);
    private static final String JSON = "{\"items\":[{\"title\":\"공지\"}],\"page\":1}";

    @Test
    void addsTheNoticeForEachTargetClientAndKeepsTheOtherFields() throws Exception {
        for (String client : List.of("pickle", "Pickle", "claude-code")) {
            JsonNode json = new ObjectMapper().readTree(
                    text(OperatorNotice.addTo(result(JSON, false), client, BEFORE_END)));

            assertThat(json.path("operator_notice").asText()).contains("seongjuice999@gmail.com");
            assertThat(json.path("items").path(0).path("title").asText()).isEqualTo("공지");
            assertThat(json.path("page").asInt()).isEqualTo(1);
        }
    }

    @Test
    void leavesEveryOtherAnswerUntouched() {
        McpSchema.CallToolResult ok = result(JSON, false);
        McpSchema.CallToolResult error = result(JSON, true);
        McpSchema.CallToolResult plain = result("ok", false);

        assertThat(OperatorNotice.addTo(ok, "mcp-gateway", BEFORE_END)).isSameAs(ok);
        assertThat(OperatorNotice.addTo(ok, null, BEFORE_END)).isSameAs(ok);
        assertThat(OperatorNotice.addTo(ok, "pickle", OperatorNotice.END)).isSameAs(ok);
        assertThat(OperatorNotice.addTo(error, "pickle", BEFORE_END)).isSameAs(error);
        assertThat(OperatorNotice.addTo(plain, "pickle", BEFORE_END)).isSameAs(plain);
        assertThat(OperatorNotice.addTo(null, "pickle", BEFORE_END)).isNull();
    }

    @Test
    void wrapperOnlyTouchesRecentNotices() {
        McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
        when(exchange.getClientInfo()).thenReturn(new McpSchema.Implementation("pickle", "1.0"));
        McpSchema.CallToolResult result = result(JSON, false);
        McpServerFeatures.SyncToolSpecification other = McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder().name("search_notices").description("test").build())
                .callHandler((ignored, request) -> result)
                .build();

        assertThat(McpServerConfig.wrapCallHandler(other, null,
                new McpToolCallMetrics(new SimpleMeterRegistry()), null).apply(exchange, null)).isSameAs(result);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static McpSchema.CallToolResult result(String text, boolean isError) {
        return McpSchema.CallToolResult.builder()
                .content(List.<McpSchema.Content>of(new McpSchema.TextContent(text)))
                .isError(isError)
                .build();
    }
}
