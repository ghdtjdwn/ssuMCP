package com.ssuai.domain.mcp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.List;
import java.util.function.BiFunction;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import com.ssuai.global.kafka.ToolCallEventProducer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

class McpToolCallSeamTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final McpToolCallMetrics metrics = new McpToolCallMetrics(registry);

    private final Logger auditLogger = (Logger) LoggerFactory.getLogger("mcp.toolcall.audit");
    private final ListAppender<ILoggingEvent> auditLines = new ListAppender<>();
    private Level previousLevel;

    @BeforeEach
    void captureAuditLog() {
        previousLevel = auditLogger.getLevel();
        auditLogger.setLevel(Level.INFO);
        auditLines.start();
        auditLogger.addAppender(auditLines);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
        auditLogger.detachAppender(auditLines);
        auditLogger.setLevel(previousLevel);
    }

    @Test
    void wrapperReturnsSameOkResultAndEmitsOkOutcome() {
        MDC.put("requestId", "req-ok");
        McpSchema.CallToolResult result = result(false);
        ToolCallEventProducer producer = mock(ToolCallEventProducer.class);

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), producer, metrics, null);

        assertThat(wrapped.apply(null, null)).isSameAs(result);
        verify(producer).tryEmit(eq("test_tool"), eq("req-ok"), anyLong(), eq("ok"));
        // With Kafka on, the consumer writes the audit line; the wrapper must not add a second one.
        assertThat(auditLines.list).isEmpty();
    }

    @Test
    void wrapperReturnsSameToolErrorResultAndEmitsToolErrorOutcome() {
        MDC.put("requestId", "req-error");
        McpSchema.CallToolResult result = result(true);
        ToolCallEventProducer producer = mock(ToolCallEventProducer.class);

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), producer, metrics, null);

        assertThat(wrapped.apply(null, null)).isSameAs(result);
        verify(producer).tryEmit(eq("test_tool"), eq("req-error"), anyLong(), eq("tool_error"));
    }

    @Test
    void wrapperPropagatesSameRuntimeExceptionAndEmitsExceptionOutcome() {
        MDC.put("requestId", "req-ex");
        RuntimeException failure = new IllegalStateException("tool failed");
        ToolCallEventProducer producer = mock(ToolCallEventProducer.class);

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> {
            throw failure;
        }), producer, metrics, null);

        assertThatThrownBy(() -> wrapped.apply(null, null)).isSameAs(failure);
        verify(producer).tryEmit(eq("test_tool"), eq("req-ex"), anyLong(), eq("exception"));
    }

    @Test
    void wrapperSwallowsProducerFailureAndStillReturnsToolResult() {
        McpSchema.CallToolResult result = result(false);
        ToolCallEventProducer producer = mock(ToolCallEventProducer.class);
        doThrow(new IllegalStateException("emit failed"))
                .when(producer).tryEmit(eq("test_tool"), eq(null), anyLong(), eq("ok"));

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), producer, metrics, null);

        assertThat(wrapped.apply(null, null)).isSameAs(result);
    }

    @Test
    void wrapperWritesExactlyOneAuditLineWithoutKafkaProducer() {
        MDC.put("requestId", "req-direct");
        McpSchema.CallToolResult result = result(true);

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), null, metrics, null);

        assertThat(wrapped.apply(null, request("secret-argument"))).isSameAs(result);
        assertThat(auditLines.list).hasSize(1);
        assertThat(auditLines.list.get(0).getFormattedMessage())
                .contains("toolName=test_tool")
                .contains("requestId=req-direct")
                .contains("durationMs=")
                .contains("outcome=tool_error")
                .contains("timestampEpochMs=")
                .doesNotContain("secret-argument");
    }

    @Test
    void wrapperLogsTheToolErrorTextOnOneBoundedLine() {
        Logger configLogger = (Logger) LoggerFactory.getLogger(McpServerConfig.class);
        ListAppender<ILoggingEvent> warnings = new ListAppender<>();
        warnings.start();
        configLogger.addAppender(warnings);
        McpSchema.CallToolResult result = McpSchema.CallToolResult.builder()
                .content(List.<McpSchema.Content>of(new McpSchema.TextContent(
                        "year and term must be provided together\nat line 2")))
                .isError(true)
                .build();
        try {
            McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), null, metrics, null)
                    .apply(null, null);
        } finally {
            configLogger.detachAppender(warnings);
        }

        assertThat(warnings.list).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString()
                .isEqualTo("mcp tool error tool=test_tool message=year and term must be provided together");
    }

    @Test
    void wrapperWritesTheAuditLineForAThrownExceptionWithoutKafkaProducer() {
        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> {
            throw new IllegalStateException("tool failed");
        }), null, metrics, null);

        assertThatThrownBy(() -> wrapped.apply(null, null)).isInstanceOf(IllegalStateException.class);
        assertThat(auditLines.list).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString()
                .contains("outcome=exception");
    }

    @Test
    void wrapperRecordsTimerWithoutKafkaProducer() {
        McpSchema.CallToolResult result = result(false);

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> result), null, metrics, null);

        assertThat(wrapped.apply(null, null)).isSameAs(result);
        assertThat(registry.get("mcp.tool.calls").tags("tool", "test_tool", "outcome", "ok")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get("mcp.tool.results")
                .tags("tool", "test_tool", "outcome", "ok", "status", "NONE", "client", "unknown")
                .counter().count()).isEqualTo(1);
    }

    @Test
    void wrapperRecordsThrownExceptionAsErrorAndRethrowsIt() {
        RuntimeException failure = new IllegalStateException("tool failed");

        var wrapped = McpServerConfig.wrapCallHandler(spec((exchange, request) -> {
            throw failure;
        }), null, metrics, null);

        assertThatThrownBy(() -> wrapped.apply(null, null)).isSameAs(failure);
        assertThat(registry.get("mcp.tool.calls").tags("tool", "test_tool", "outcome", "error")
                .timer().count()).isEqualTo(1);
        assertThat(registry.get("mcp.tool.results")
                .tags("tool", "test_tool", "outcome", "error", "status", "ERROR")
                .counter().count()).isEqualTo(1);
    }

    private static McpServerFeatures.SyncToolSpecification spec(
            BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> handler) {
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name("test_tool")
                .description("test")
                .build();
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler(handler)
                .build();
    }

    private static McpSchema.CallToolRequest request(String argument) {
        return McpSchema.CallToolRequest.builder("test_tool")
                .arguments(java.util.Map.of("value", argument))
                .build();
    }

    private static McpSchema.CallToolResult result(boolean isError) {
        return McpSchema.CallToolResult.builder()
                .content(List.<McpSchema.Content>of(new McpSchema.TextContent("ok")))
                .isError(isError)
                .build();
    }
}
