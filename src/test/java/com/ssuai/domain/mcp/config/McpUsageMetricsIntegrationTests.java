package com.ssuai.domain.mcp.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.ssuai.domain.auth.mcp.McpAuthService;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.library.reservation.intent.KafkaLibraryIntentStatusBus;
import com.ssuai.domain.library.reservation.intent.LibraryIntentStatusBus;
import com.ssuai.domain.meal.connector.MealConnector;
import com.ssuai.global.kafka.ToolCallEventProducer;
import com.ssuai.global.observability.UserGauges;

/**
 * The usage metrics through the real MCP wiring, with both Kafka flags off as in production
 * after the broker is retired.
 */
@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"ssuai.kafka.enabled=false", "ssuai.kafka.intent-bus.enabled=false"})
class McpUsageMetricsIntegrationTests {

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private UserGauges userGauges;

    @Test
    void kafkaIsFullyOffAndTheToolTimerIsStillInstalled() {
        assertThat(context.getBeansOfType(ToolCallEventProducer.class)).isEmpty();
        assertThat(context.getBeansOfType(KafkaLibraryIntentStatusBus.class)).isEmpty();
        assertThat(context.getBean(LibraryIntentStatusBus.class)).isNotInstanceOf(KafkaLibraryIntentStatusBus.class);
        assertThat(context.getBeansOfType(MealConnector.class).values()).allMatch(AopUtils::isAopProxy);
    }

    @Test
    void toolCallsRecordStatusOutcomeAndClient() throws Exception {
        Logger auditLogger = (Logger) LoggerFactory.getLogger("mcp.toolcall.audit");
        Level previousLevel = auditLogger.getLevel();
        auditLogger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> auditLines = new ListAppender<>();
        auditLines.start();
        auditLogger.addAppender(auditLines);
        try (McpSyncClient client = openClient("claude-ai")) {
            client.initialize();

            String sessionId = JSON.readTree(text(call(client, "start_auth", Map.of("provider", "SAINT"))))
                    .path("mcpSessionId").asText();
            assertThat(sessionId).isNotBlank();

            McpSchema.CallToolResult ok = call(client, "get_auth_status", Map.of("mcp_session_id", sessionId));
            assertThat(text(ok)).startsWith("{\"status\":\"OK\"");
            McpSchema.CallToolResult authRequired = call(client, "get_my_schedule", Map.of("mcp_session_id", sessionId));
            assertThat(text(authRequired)).startsWith("{\"status\":\"AUTH_REQUIRED\"");
            McpSchema.CallToolResult thrown = call(client, "get_meal_by_date", Map.of("date", "not-a-date"));
            assertThat(thrown.isError()).isTrue();
        } finally {
            auditLogger.detachAppender(auditLines);
            auditLogger.setLevel(previousLevel);
        }

        // Kafka is off: one audit line per call, written directly, without tool arguments.
        assertThat(auditLines.list).extracting(ILoggingEvent::getFormattedMessage)
                .hasSize(4)
                .allSatisfy(line -> assertThat(line).doesNotContain("not-a-date"))
                .filteredOn(line -> line.contains("toolName=get_meal_by_date"))
                .singleElement().asString().contains("outcome=tool_error");

        assertThat(count("start_auth", "ok", "LOGIN_STARTED")).isEqualTo(1);
        assertThat(count("get_auth_status", "ok", "OK")).isEqualTo(1);
        assertThat(count("get_my_schedule", "refused", "AUTH_REQUIRED")).isEqualTo(1);
        assertThat(count("get_meal_by_date", "error", "ERROR")).isEqualTo(1);

        Timer timer = registry.get("mcp.tool.calls").tags("tool", "get_auth_status").timer();
        assertThat(timer.takeSnapshot().histogramCounts())
                .extracting(CountAtBucket::bucket)
                .containsExactly(1e8, 5e8, 1e9, 3e9, 1e10, 3e10);
    }

    @Test
    void loginStartIsCountedThroughTheRealController() throws Exception {
        McpAuthService auth = context.getBean(McpAuthService.class);
        String rawState = auth.generateState(auth.createSession().id(), McpProviderType.SAINT).state();
        String state = URLEncoder.encode(rawState, StandardCharsets.UTF_8);
        double before = registry.counter("auth.start", "provider", "saint", "channel", "mcp").count();
        HttpClient client = HttpClient.newHttpClient();
        URI start = URI.create("http://localhost:" + port + "/api/mcp/auth/saint/start");

        HttpResponse<String> warning = client.send(
                HttpRequest.newBuilder(URI.create(start + "?state=" + state))
                        .timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(warning.statusCode()).isEqualTo(200);
        assertThat(warning.body()).contains("내가 요청한 연결이 맞아요");

        // A cross-site page auto-submitting the warning's form is refused by the CSRF Origin guard.
        HttpResponse<Void> crossSite = client.send(
                HttpRequest.newBuilder(start).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Origin", "https://evil.example")
                        .POST(HttpRequest.BodyPublishers.ofString("state=" + state)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(crossSite.statusCode()).isEqualTo(403);
        assertThat(registry.counter("auth.start", "provider", "saint", "channel", "mcp").count())
                .isEqualTo(before);

        HttpResponse<Void> response = client.send(
                HttpRequest.newBuilder(start).timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString("state=" + state)).build(),
                HttpResponse.BodyHandlers.discarding());

        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(registry.counter("auth.start", "provider", "saint", "channel", "mcp").count())
                .isEqualTo(before + 1);
        // The real filter chain keeps the proof cookie and the no-store on the redirect.
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.headers().allValues("Set-Cookie")).anySatisfy(cookie -> assertThat(cookie)
                .startsWith("ssuai_mcp_link_saint=")
                .contains("Path=/api/mcp/auth/saint/callback", "Max-Age=600", "HttpOnly", "SameSite=Lax"));

        // A callback from a browser that never pressed "continue" is refused and leaves the state usable.
        HttpResponse<String> unconfirmed = client.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/mcp/auth/saint/callback?state=" + state)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unconfirmed.body()).contains("확인 화면을 거치지 않은 연결입니다.");
        assertThat(auth.peekState(rawState)).isPresent();
    }

    @Test
    void userGaugesReadCachedDatabaseCounts() {
        Instant now = Instant.now();
        jdbcTemplate.update("insert into students (student_id, name, created_at, last_login_at) values (?, ?, ?, ?)",
                "metrics-test", "test", Timestamp.from(now), Timestamp.from(now));
        jdbcTemplate.update("insert into mcp_sessions (session_id, created_at, expires_at) values (?, ?, ?)",
                "metrics-test-session", Timestamp.from(now), Timestamp.from(now.plus(Duration.ofHours(1))));

        userGauges.refresh();

        Long students = jdbcTemplate.queryForObject("select count(*) from students", Long.class);
        Long sessions = jdbcTemplate.queryForObject(
                "select count(*) from mcp_sessions where expires_at > ?", Long.class, Timestamp.from(Instant.now()));
        assertThat(registry.get("ssuai.users.registered").gauge().value()).isEqualTo(students.doubleValue());
        assertThat(registry.get("ssuai.users.login.today").gauge().value()).isBetween(1.0, students.doubleValue());
        assertThat(registry.get("mcp.sessions.active").gauge().value()).isEqualTo(sessions.doubleValue());
    }

    private long count(String tool, String outcome, String status) {
        assertThat(registry.get("mcp.tool.calls").tags("tool", tool, "outcome", outcome).timer().count())
                .isEqualTo(1);
        return (long) registry.get("mcp.tool.results")
                .tags("tool", tool, "outcome", outcome, "status", status, "client", "claude")
                .counter().count();
    }

    private static McpSchema.CallToolResult call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        return client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private McpSyncClient openClient(String clientName) {
        return McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                        .connectTimeout(Duration.ofSeconds(5))
                        .build())
                .clientInfo(new McpSchema.Implementation(clientName, "1.0"))
                .requestTimeout(Duration.ofSeconds(10))
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }
}
