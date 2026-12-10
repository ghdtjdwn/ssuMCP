package com.ssuai.global.access;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.ssuai.domain.auth.mcp.McpAuthService;
import com.ssuai.domain.auth.mcp.McpAuthSessionId;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.user.entity.Student;
import com.ssuai.global.auth.JwtProvider;
import com.ssuai.global.observability.AuthMetrics;

/** Access events through the real filters and MCP wiring (ADR 0107). */
@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"ssuai.access.hmac-key=test-usage-hmac-key-0123456789abcdef",
                "ssuai.kafka.enabled=false", "ssuai.kafka.intent-bus.enabled=false"})
class AccessEventIntegrationTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "secret-20239999";

    @LocalServerPort
    private int port;

    @Autowired
    private AccessIdentity accessIdentity;

    @Autowired
    private JwtProvider jwtProvider;

    @Autowired
    private AccessEventStore store;

    @Autowired
    private AuthMetrics authMetrics;

    @Autowired
    private AccessLog accessLog;

    @Autowired
    private McpAuthService mcpAuthService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final Logger logger = (Logger) LoggerFactory.getLogger("ssuai.access");
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();
    private Level previous;

    @BeforeEach
    void capture() {
        previous = logger.getLevel();
        logger.setLevel(Level.INFO);
        lines.start();
        logger.addAppender(lines);
    }

    @AfterEach
    void release() {
        logger.detachAppender(lines);
        logger.setLevel(previous);
    }

    @Test
    void mcpToolCallsCarryThePersonOfTheirSessionAndNothingSensitive() throws Exception {
        String sessionId;
        try (McpSyncClient client = openClient()) {
            client.initialize();
            sessionId = JSON.readTree(text(call(client, "start_auth", Map.of("provider", "SAINT"))))
                    .path("mcpSessionId").asText();
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, true, "20231234", sessionId);
            // A library login with someone else's typed id must not change who the session belongs to.
            authMetrics.result(McpProviderType.LIBRARY, AuthMetrics.Channel.MCP, true, "20990001", sessionId);
            call(client, "get_auth_status", Map.of("mcp_session_id", sessionId));
            call(client, "get_meal_by_date", Map.of("date", SECRET));
            call(client, "get_auth_status", Map.of("mcp_session_id", sessionId));
        }

        List<JsonNode> events = events();
        JsonNode connect = first(events, "session", "connect");
        assertThat(connect.get("channel").asText()).isEqualTo("mcp");
        assertThat(connect.get("client").asText()).isEqualTo("claude-ai");
        assertThat(connect.get("session").asText()).matches("s:[0-9a-f]{16}");
        JsonNode created = first(events, "session", "create");
        JsonNode status = first(events, "tool", "get_auth_status");
        assertThat(status.get("user").asText()).isEqualTo("u:f8bbb7da574ced40");
        assertThat(status.get("client").asText()).isEqualTo("claude-ai");
        assertThat(status.get("status").asText()).isEqualTo("OK");
        assertThat(status.get("session").asText()).matches("s:[0-9a-f]{16}");
        assertThat(created.get("session").asText()).isEqualTo(status.get("session").asText());
        JsonNode failed = first(events, "tool", "get_meal_by_date");
        assertThat(failed.get("outcome").asText()).isEqualTo("error");
        assertThat(first(events, "session", "disconnect").get("client").asText()).isEqualTo("claude-ai");
        // A client reusing its transport for many calls connects once.
        assertThat(events).filteredOn(e -> e.get("action").asText().equals("connect")).hasSize(1);
        assertNoSensitiveData(sessionId);
        assertThat(events).noneMatch(e -> e.toString().contains("20990001"));

        // The private row names the person; no raw address column exists at all.
        store.flushEvents();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select student_id, user_ref, client, action from access_events where session = ? and action = 'get_auth_status'",
                status.get("session").asText());
        assertThat(rows).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("STUDENT_ID")).isEqualTo("20231234");
            assertThat(row.get("USER_REF")).isEqualTo("u:f8bbb7da574ced40");
        });
        assertThat(jdbcTemplate.queryForList("select column_name from information_schema.columns"
                + " where lower(table_name) = 'access_events'", String.class))
                .noneMatch(column -> column.equalsIgnoreCase("ip"));
        assertThat(jdbcTemplate.queryForObject("select count(*) from access_events where student_id = '20990001'",
                Integer.class)).isZero();

        // With no u-SAINT or LMS login left, the session no longer names the person.
        mcpAuthService.unlinkProvider(new McpAuthSessionId(sessionId), McpProviderType.LIBRARY);
        assertThat(jdbcTemplate.queryForObject("select student_id from mcp_sessions where session_id = ?",
                String.class, sessionId)).isNull();
    }

    @Test
    void restRequestsUseTheRouteTemplateAndTheSignedInPerson() throws Exception {
        jdbcTemplate.update("merge into students (student_id, name, major, created_at, last_login_at)"
                + " key (student_id) values ('20231234', '테스트', '컴퓨터학부', current_timestamp, current_timestamp)");
        String token = jwtProvider.issueAccess(new Student("20231234", "테스트", null, null, Instant.now()));
        accessLog.login("SAINT", AccessLog.Channel.WEB, true, "20231234");
        HttpClient http = HttpClient.newHttpClient();
        http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/meals/today?q=" + SECRET))
                        .header("Authorization", "Bearer " + token)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0) AppleWebKit/537.36 Chrome/131.0 Safari/537.36")
                        .GET().build(), HttpResponse.BodyHandlers.discarding());
        http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health")).GET().build(),
                HttpResponse.BodyHandlers.discarding());
        http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/meals/weekly"))
                .header("X-Forwarded-For", "203.0.113.50").GET().build(), HttpResponse.BodyHandlers.discarding());

        List<JsonNode> events = events();
        JsonNode meal = first(events, "request", "GET /api/meals/today");
        assertThat(meal.get("user").asText()).isEqualTo("u:f8bbb7da574ced40");
        assertThat(meal.get("client").asText()).isEqualTo("browser");
        assertThat(meal.get("channel").asText()).isEqualTo("web");
        assertThat(meal.get("status").asText()).isEqualTo("200");
        assertThat(meal.get("rid").asText()).matches("[A-Za-z0-9-]{1,64}").isNotEqualTo("none");
        assertThat(events).noneMatch(e -> e.get("action").asText().contains("actuator"));
        assertNoSensitiveData(token);
        assertThat(settled()).allSatisfy(line -> assertThat(line.getFormattedMessage())
                .doesNotContain("테스트").doesNotContain("컴퓨터학부").doesNotContain("203.0.113.50"));

        // Signed-in request: one identifiable row with the profile from the students table.
        store.flushEvents();
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select student_id, name, major, user_ref from access_events where rid = ?", meal.get("rid").asText());
        assertThat(row).containsEntry("STUDENT_ID", "20231234").containsEntry("NAME", "테스트")
                .containsEntry("MAJOR", "컴퓨터학부").containsEntry("USER_REF", "u:f8bbb7da574ced40");
        // Anonymous public request: no row, only the daily count.
        store.flushAnonymous();
        assertThat(jdbcTemplate.queryForObject("select count(*) from access_events where action = 'GET /api/meals/weekly'",
                Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("select sum(events) from access_anon_daily"
                + " where action = 'GET /api/meals/weekly'", Long.class)).isPositive();
    }

    private void assertNoSensitiveData(String alsoSecret) throws Exception {
        for (ILoggingEvent line : settled()) {
            assertThat(line.getFormattedMessage())
                    .startsWith("{\"kind\":\"access\",\"v\":1,")
                    .doesNotContain(SECRET).doesNotContain("20231234").doesNotContain(alsoSecret);
        }
    }

    // Server threads finish writing after the client already has its response; wait until quiet.
    private List<ILoggingEvent> settled() throws Exception {
        int seen = -1;
        for (int i = 0; i < 40; i++) {
            Thread.sleep(50);
            int now;
            synchronized (lines) {
                now = lines.list.size();
            }
            if (now == seen) {
                break;
            }
            seen = now;
        }
        synchronized (lines) {
            return new ArrayList<>(lines.list);
        }
    }

    private List<JsonNode> events() throws Exception {
        List<JsonNode> events = new ArrayList<>();
        for (ILoggingEvent line : settled()) {
            JsonNode event = JSON.readTree(line.getFormattedMessage());
            assertThat(AccessLogTests.fieldNames(event)).containsExactlyElementsOf(AccessLogTests.FIELDS);
            events.add(event);
        }
        return events;
    }

    private static JsonNode first(List<JsonNode> events, String type, String action) {
        return events.stream()
                .filter(e -> e.get("type").asText().equals(type) && e.get("action").asText().equals(action))
                .findFirst().orElseThrow(() -> new AssertionError("no " + type + " " + action + " in " + events));
    }

    private static McpSchema.CallToolResult call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        return client.callTool(McpSchema.CallToolRequest.builder(tool).arguments(arguments).build());
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private McpSyncClient openClient() {
        return McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                        .connectTimeout(Duration.ofSeconds(5)).build())
                .clientInfo(new McpSchema.Implementation("claude-ai", "1.0"))
                .requestTimeout(Duration.ofSeconds(10))
                .initializationTimeout(Duration.ofSeconds(10))
                .build();
    }
}
