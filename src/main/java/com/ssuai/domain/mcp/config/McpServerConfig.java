package com.ssuai.domain.mcp.config;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.ai.mcp.McpToolUtils;
import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStreamableServerTransportProvider;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.mcp.tool.AcademicPolicyMcpTools;
import com.ssuai.domain.mcp.tool.CampusMcpTools;
import com.ssuai.domain.mcp.tool.ConfirmActionMcpTool;
import com.ssuai.domain.mcp.tool.DormMcpTools;
import com.ssuai.domain.mcp.tool.LibraryAvailableSeatsMcpTool;
import com.ssuai.domain.mcp.tool.LibraryBookMcpTool;
import com.ssuai.domain.mcp.tool.LibraryCancelMcpTool;
import com.ssuai.domain.mcp.tool.LibraryCurrentSeatMcpTool;
import com.ssuai.domain.mcp.tool.LibrarySeatCatalogMcpTool;
import com.ssuai.domain.mcp.tool.LibraryLoansMcpTool;
import com.ssuai.domain.mcp.tool.LibraryReservationMcpTool;
import com.ssuai.domain.mcp.tool.LibraryRoomAvailableSeatsMcpTool;
import com.ssuai.domain.mcp.tool.LibrarySeatMcpTool;
import com.ssuai.domain.mcp.tool.LibrarySeatRecommendationMcpTool;
import com.ssuai.domain.mcp.tool.LibrarySwapMcpTool;
import com.ssuai.domain.mcp.tool.LibraryWaitMcpTool;
import com.ssuai.domain.mcp.tool.LmsAssignmentsMcpTool;
import com.ssuai.domain.mcp.tool.LmsDashboardMcpTool;
import com.ssuai.domain.mcp.tool.LmsMaterialsMcpTool;
import com.ssuai.domain.mcp.tool.LmsMaterialExportMcpTool;
import com.ssuai.domain.mcp.tool.LmsCourseworkMcpTools;
import com.ssuai.domain.mcp.tool.LmsMaterialReadMcpTool;
import com.ssuai.domain.mcp.tool.MealMcpTools;
import com.ssuai.domain.mcp.tool.McpAuthMcpTools;
import com.ssuai.domain.mcp.tool.NoticeMcpTools;
import com.ssuai.domain.mcp.tool.SaintExtendedMcpTools;
import com.ssuai.domain.mcp.tool.SaintGradesMcpTool;
import com.ssuai.domain.mcp.tool.SaintScheduleMcpTool;
import com.ssuai.global.access.AccessLog;
import com.ssuai.global.kafka.ToolCallEvent;
import com.ssuai.global.kafka.ToolCallEventProducer;
import com.ssuai.global.observability.ToolCallAuditLog;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;

@Configuration
class McpServerConfig {

    /**
     * Tools that write/modify state: auth session creation and logout.
     * All other tools are read-only data queries.
     */
    private static final Set<String> DESTRUCTIVE_TOOLS = Set.of("logout_provider", "logout_all", "cancel_library_wait");
    private static final Set<String> WRITE_TOOLS = Set.of(
            "start_auth",
            "logout_provider",
            "logout_all",
            "prepare_reserve_library_seat",
            "prepare_cancel_library_seat",
            "prepare_swap_library_seat",
            "wait_for_library_seat",
            "cancel_library_wait",
            "confirm_action",
            "prepare_lms_material_export",
            "confirm_lms_material_export",
            "export_all_lms_materials");
    private static final Set<String> PLAYMCP_TOOLS = Set.of(
            "start_auth",
            "logout_all",
            "get_my_schedule",
            "get_my_grades",
            "get_my_assignments",
            "get_lms_dashboard",
            "recommend_library_seats",
            "prepare_reserve_library_seat",
            "confirm_action");

    @Bean
    ToolCallbackProvider ssuaiMcpTools(
            @Value("${ssuai.mcp.tool-profile:full}") String toolProfile,
            MealMcpTools mealMcpTools,
            DormMcpTools dormMcpTools,
            CampusMcpTools campusMcpTools,
            McpAuthMcpTools mcpAuthMcpTools,
            LibrarySeatMcpTool libraryMcpTool,
            LibrarySeatCatalogMcpTool librarySeatCatalogMcpTool,
            LibrarySeatRecommendationMcpTool librarySeatRecommendationMcpTool,
            LibraryAvailableSeatsMcpTool libraryAvailableSeatsMcpTool,
            LibraryRoomAvailableSeatsMcpTool libraryRoomAvailableSeatsMcpTool,
            LibraryBookMcpTool libraryBookMcpTool,
            LibraryLoansMcpTool libraryLoansMcpTool,
            LibraryReservationMcpTool libraryReservationMcpTool,
            LibraryCancelMcpTool libraryCancelMcpTool,
            LibraryCurrentSeatMcpTool libraryCurrentSeatMcpTool,
            LibrarySwapMcpTool librarySwapMcpTool,
            LibraryWaitMcpTool libraryWaitMcpTool,
            ConfirmActionMcpTool confirmActionMcpTool,
            SaintScheduleMcpTool saintScheduleMcpTool,
            SaintGradesMcpTool saintGradesMcpTool,
            SaintExtendedMcpTools saintExtendedMcpTools,
            LmsAssignmentsMcpTool lmsAssignmentsMcpTool,
            LmsDashboardMcpTool lmsDashboardMcpTool,
            LmsMaterialsMcpTool lmsMaterialsMcpTool,
            LmsMaterialExportMcpTool lmsMaterialExportMcpTool,
            LmsMaterialReadMcpTool lmsMaterialReadMcpTool,
            LmsCourseworkMcpTools lmsCourseworkMcpTools,
            NoticeMcpTools noticeMcpTools,
            AcademicPolicyMcpTools academicPolicyMcpTools
    ) {
        Object[] toolObjects = switch (toolProfile) {
            case "full" -> new Object[] {
                        mealMcpTools,
                        dormMcpTools,
                        campusMcpTools,
                        mcpAuthMcpTools,
                        libraryMcpTool,
                        librarySeatCatalogMcpTool,
                        librarySeatRecommendationMcpTool,
                        libraryAvailableSeatsMcpTool,
                        libraryRoomAvailableSeatsMcpTool,
                        libraryBookMcpTool,
                        libraryLoansMcpTool,
                        libraryReservationMcpTool,
                        libraryCancelMcpTool,
                        libraryCurrentSeatMcpTool,
                        librarySwapMcpTool,
                        libraryWaitMcpTool,
                        confirmActionMcpTool,
                        saintScheduleMcpTool,
                        saintGradesMcpTool,
                        saintExtendedMcpTools,
                        lmsAssignmentsMcpTool,
                        lmsDashboardMcpTool,
                        lmsMaterialsMcpTool,
                        lmsMaterialExportMcpTool,
                        lmsMaterialReadMcpTool,
                        lmsCourseworkMcpTools,
                        noticeMcpTools,
                        academicPolicyMcpTools};
            // The PlayMCP client has a bounded tool limit. This profile keeps the
            // user-authorized school-data surface and the explicit prepare → confirm
            // library reservation workflow.
            case "playmcp" -> new Object[] {
                        mcpAuthMcpTools,
                        librarySeatRecommendationMcpTool,
                        libraryReservationMcpTool,
                        confirmActionMcpTool,
                        saintScheduleMcpTool,
                        saintGradesMcpTool,
                        lmsAssignmentsMcpTool,
                        lmsDashboardMcpTool};
            default -> throw new IllegalArgumentException(
                    "Unsupported ssuai.mcp.tool-profile: " + toolProfile + " (expected full or playmcp)");
        };

        ToolCallbackProvider provider = MethodToolCallbackProvider.builder()
                .toolObjects(toolObjects)
                .build();
        if (!"playmcp".equals(toolProfile)) {
            return provider;
        }

        ToolCallback[] profileCallbacks = Arrays.stream(provider.getToolCallbacks())
                .filter(callback -> PLAYMCP_TOOLS.contains(callback.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
        if (profileCallbacks.length != PLAYMCP_TOOLS.size()) {
            throw new IllegalStateException("PlayMCP tool profile did not resolve every required tool");
        }
        return () -> profileCallbacks;
    }

    /**
     * Converts the selected tool callbacks into MCP tool specifications and adds MCP tool
     * annotations (readOnlyHint, destructiveHint) so that Claude and other MCP clients can
     * group tools visually into "Read-only tools" and "Write/delete tools" sections.
     *
     * <p>Spring AI's own ToolCallbackProvider converter is disabled
     * ({@code spring.ai.mcp.server.tool-callback-converter=false}) so this list is the only
     * tool registration, built with public SDK/Spring AI API instead of rewriting the
     * server builder's private tool list.
     *
     * <p>Annotation semantics:
     * <ul>
     *   <li>readOnlyHint=true — tool only reads data, no side effects</li>
     *   <li>destructiveHint=true — tool deletes or invalidates state (logout operations)</li>
     * </ul>
     */
    @Bean
    List<McpServerFeatures.SyncToolSpecification> ssuaiMcpToolSpecifications(
            @Qualifier("ssuaiMcpTools") ToolCallbackProvider ssuaiMcpTools,
            ObjectProvider<ToolCallEventProducer> producerProvider,
            McpToolCallMetrics metrics,
            AccessLog accessLog) {
        ToolCallEventProducer producer = producerProvider.getIfAvailable();
        return Arrays.stream(ssuaiMcpTools.getToolCallbacks())
                .map(McpToolUtils::toSyncToolSpecification)
                .map(tool -> withAnnotations(tool, producer, metrics, accessLog))
                .toList();
    }

    @Bean
    McpServerCustomizer<McpServer.SyncSpecification<?>> ssuaiMcpServerCustomizer() {
        return spec -> {
            // WebMVC servlet mode requires immediate (non-deferred) execution.
            spec.immediateExecution(true);
            // MCP SDK 2.x validates tool arguments against the input schema by default and
            // answers isError=true itself. Keep the 0.18 contract: tools receive the
            // arguments and return their own status envelopes (e.g. INVALID_SESSION).
            spec.validateToolInputs(false);
        };
    }

    /**
     * The auto-configuration builds the streamable transport without an idle timeout and with
     * the builder's 100,000-session cap; it applies these customizers before {@code build()}.
     */
    @Bean
    McpServerCustomizer<WebMvcStreamableServerTransportProvider.Builder> ssuaiMcpTransportCustomizer(
            @Value("${ssuai.mcp.transport.session-idle-timeout:24h}") Duration sessionIdleTimeout,
            @Value("${ssuai.mcp.transport.max-sessions:20000}") long maxSessions) {
        return builder -> builder.sessionIdleTimeout(sessionIdleTimeout).maxSessions(maxSessions);
    }

    private static McpServerFeatures.SyncToolSpecification withAnnotations(
            McpServerFeatures.SyncToolSpecification original,
            ToolCallEventProducer producer,
            McpToolCallMetrics metrics,
            AccessLog accessLog) {

        String name = original.tool().name();
        boolean readOnly = !WRITE_TOOLS.contains(name);
        boolean destructive = DESTRUCTIVE_TOOLS.contains(name);

        McpSchema.ToolAnnotations annotations = new McpSchema.ToolAnnotations(
                displayTitle(name),
                readOnly,    // readOnlyHint: true for all data-query tools
                destructive, // destructiveHint: true only for logout operations
                readOnly,    // idempotentHint: read operations are safe to retry
                true,        // openWorldHint: tools use current campus data sources
                null         // returnDirect
        );

        McpSchema.Tool annotatedTool = McpSchema.Tool.builder(
                        original.tool().name(), withoutSchemaDialect(original.tool().inputSchema()))
                .description(original.tool().description())
                .annotations(annotations)
                .build();

        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(annotatedTool)
                .callHandler(wrapCallHandler(original, producer, metrics, accessLog))
                .build();
    }

    // SDK 0.18 dropped the generator's "$schema" key; SDK 2.x keeps the raw map. Strip it so the
    // tools/list schema stays byte-for-byte what existing clients and LLM bridges already accept.
    private static Map<String, Object> withoutSchemaDialect(Map<String, Object> inputSchema) {
        Map<String, Object> schema = new LinkedHashMap<>(inputSchema);
        schema.remove("$schema");
        return schema;
    }

    private static String displayTitle(String toolName) {
        return toolName.replace('_', ' ');
    }

    /**
     * Times every tool call into {@code mcp.tool.calls} and leaves exactly one audit record per call:
     * through Kafka when the producer exists ({@code ssuai.kafka.enabled=true}; the consumer writes
     * the {@code mcp.toolcall.audit} line), otherwise by writing that line here. Also writes the
     * call's access event (ADR 0107), plus a {@code logout} event for the logout tools.
     */
    private static final Set<String> LOGOUT_TOOLS = Set.of("logout_provider", "logout_all");

    // Only a known provider name leaves this method; anything else the client sent is dropped.
    private static String logoutProvider(McpSchema.CallToolRequest request) {
        Object provider = request == null || request.arguments() == null ? null : request.arguments().get("provider");
        if (provider instanceof String name) {
            for (McpProviderType type : McpProviderType.values()) {
                if (type.name().equalsIgnoreCase(name.strip())) {
                    return type.name();
                }
            }
        }
        return null;
    }

    private static final Logger TOOL_ERRORS = LoggerFactory.getLogger(McpServerConfig.class);

    // Only the length: tool error texts quote the caller's arguments, which are never stored.
    private static int errorLength(McpSchema.CallToolResult result) {
        return result.content() != null && !result.content().isEmpty()
                && result.content().get(0) instanceof McpSchema.TextContent text && text.text() != null
                ? text.text().length() : 0;
    }

    static BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest, McpSchema.CallToolResult> wrapCallHandler(
            McpServerFeatures.SyncToolSpecification original,
            ToolCallEventProducer producer,
            McpToolCallMetrics metrics,
            AccessLog accessLog) {

        var delegate = original.callHandler();
        String toolName = original.tool().name();
        return (exchange, request) -> {
            long start = System.nanoTime();
            String requestId = MDC.get("requestId");
            String outcome = "ok";
            McpSchema.CallToolResult result = null;
            try {
                result = delegate.apply(exchange, request);
                if (result != null && Boolean.TRUE.equals(result.isError())) {
                    outcome = "tool_error";
                    // Spring AI turns a thrown tool exception into this result without logging it.
                    TOOL_ERRORS.warn("mcp tool error tool={} message_length={}", toolName, errorLength(result));
                }
                if (OperatorNotice.TOOL.equals(toolName) && exchange != null && exchange.getClientInfo() != null) {
                    return OperatorNotice.addTo(result, exchange.getClientInfo().name(), Instant.now());
                }
                return result;
            } catch (RuntimeException ex) {
                outcome = "exception";
                throw ex;
            } finally {
                long elapsedNanos = System.nanoTime() - start;
                long durationMs = elapsedNanos / 1_000_000L;
                try {
                    McpToolCallMetrics.Result classified = metrics.record(toolName, exchange, result, elapsedNanos);
                    if (accessLog != null) {
                        McpSchema.Implementation clientInfo = exchange == null ? null : exchange.getClientInfo();
                        accessLog.tool(toolName, clientInfo == null ? null : clientInfo.name(), classified.outcome(),
                                classified.status(), durationMs);
                        if (LOGOUT_TOOLS.contains(toolName)) {
                            accessLog.logout("logout_all".equals(toolName) ? "logout" : "unlink",
                                    logoutProvider(request), AccessLog.Channel.MCP, classified.status());
                        }
                    }
                } catch (Throwable ignored) {
                }
                try {
                    if (producer != null) {
                        producer.tryEmit(toolName, requestId, durationMs, outcome);
                    } else {
                        ToolCallAuditLog.write(new ToolCallEvent(toolName, requestId, durationMs, outcome,
                                System.currentTimeMillis(), ToolCallEvent.SCHEMA_VERSION));
                    }
                } catch (Throwable ignored) {
                }
            }
        };
    }
}
