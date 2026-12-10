package com.ssuai.global.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;

import com.ssuai.global.auth.AuthAttributes;

class AccessLogTests {

    static final List<String> FIELDS = List.of("kind", "v", "ts", "service", "type", "channel", "user", "session",
            "client", "provider", "action", "outcome", "status", "duration_ms", "ip_prefix", "geo_country", "geo_city",
            "geo_lat", "geo_lon", "net_org", "via", "ua", "rid");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CHROME = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private final Logger logger = (Logger) LoggerFactory.getLogger("ssuai.access");
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();
    private Level previous;
    private final AccessEventStore store = mock(AccessEventStore.class);
    private final AccessLog accessLog = new AccessLog(
            AccessIdentityTests.identity(AccessIdentityTests.KEY, ""), new AccessGeo("", ""), store, 1,
            Clock.fixed(Instant.parse("2026-12-02T03:04:05.678Z"), ZoneOffset.UTC));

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
    void requestEventHasExactlyTheContractFieldsAndNoPathIdsOrQuery() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/notices/20239999");
        request.setQueryString("q=secret-query");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/notices/{id}");
        request.setAttribute(AuthAttributes.STUDENT_ID, "20231234");
        request.addHeader("User-Agent", CHROME);
        request.addHeader("X-Forwarded-For", "203.0.113.77");

        accessLog.request(request, 200, 12);

        JsonNode event = only();
        assertThat(fieldNames(event)).containsExactlyElementsOf(FIELDS);
        assertThat(event.get("kind").asText()).isEqualTo("access");
        assertThat(event.get("ts").asText()).isEqualTo("2026-12-02T03:04:05.678Z");
        assertThat(event.get("type").asText()).isEqualTo("request");
        assertThat(event.get("action").asText()).isEqualTo("GET /api/notices/{id}");
        assertThat(event.get("user").asText()).isEqualTo("u:f8bbb7da574ced40");
        assertThat(event.get("client").asText()).isEqualTo("browser");
        assertThat(event.get("ua").asText()).isEqualTo("chrome 131 macos");
        assertThat(event.get("via").asText()).isEqualTo("direct");
        assertThat(event.get("ip_prefix").asText()).isEqualTo("203.0.113.0/24");
        assertThat(lines.list.get(0).getFormattedMessage())
                .startsWith("{\"kind\":\"access\",\"v\":1,")
                .doesNotContain("20239999").doesNotContain("secret-query").doesNotContain("20231234")
                .doesNotContain("203.0.113.77");
        assertThat(event.get("geo_country").asText()).isEqualTo("none");
        assertThat(event.get("geo_lat").isNull()).isTrue();

        // The private row has the person; the shipped line above does not.
        ArgumentCaptor<AccessEvent> row = ArgumentCaptor.forClass(AccessEvent.class);
        verify(store).offer(row.capture());
        assertThat(row.getValue().studentId()).isEqualTo("20231234");
        assertThat(row.getValue().userRef()).isEqualTo("u:f8bbb7da574ced40");
        assertThat(row.getValue().ipPrefix()).isEqualTo("203.0.113.0/24");
        assertThat(row.getValue().toString()).doesNotContain("203.0.113.77");
    }

    @Test
    void hostileHeadersCannotBreakTheLineOrAddFields() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/meals/today");
        request.addHeader("User-Agent", "evil\",\"user\":\"u:0000000000000000\"}\n{\"kind\":\"access\"");
        request.addHeader("X-Trace-Id", "abc\"def");
        request.addHeader("X-Forwarded-For", "\"1.2.3.4\",\"x\":\"y");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/**");

        accessLog.request(request, 404, 3);

        String line = lines.list.get(0).getFormattedMessage();
        assertThat(line).doesNotContain("\n");
        JsonNode event = JSON.readTree(line);
        assertThat(fieldNames(event)).containsExactlyElementsOf(FIELDS);
        assertThat(event.get("user").asText()).isEqualTo("anon");
        assertThat(event.get("ua").asText()).isEqualTo("other");
        assertThat(event.get("rid").asText()).isEqualTo("none");
        assertThat(event.get("ip_prefix").asText()).isEqualTo("none");
        assertThat(event.get("action").asText()).isEqualTo("GET UNMATCHED");
        assertThat(event.get("outcome").asText()).isEqualTo("refused");
    }

    @Test
    void onlyTheTrustedHopIsBelievedAndCallerKindsAreMarked() throws Exception {
        MockHttpServletRequest spoofed = request("GET", "/api/meals/today");
        spoofed.addHeader("X-Forwarded-For", "8.8.8.8, 198.51.100.9");
        accessLog.request(spoofed, 200, 1);

        MockHttpServletRequest internal = request("POST", "/api/auth/me");
        internal.setRemoteAddr("172.18.0.5");
        accessLog.request(internal, 200, 1);

        MockHttpServletRequest proxied = request("GET", "/api/meals/today");
        proxied.addHeader("X-Forwarded-For", "76.76.21.21");
        proxied.addHeader("x-vercel-id", "icn1::abc");
        proxied.addHeader("User-Agent", "node");
        accessLog.request(proxied, 200, 1);

        MockHttpServletRequest v6 = request("GET", "/api/meals/today");
        v6.addHeader("X-Forwarded-For", "2001:db8:1234:5678::1");
        v6.addHeader("User-Agent", "python-httpx/0.28.1 extra");
        accessLog.request(v6, 200, 1);

        List<JsonNode> events = all();
        assertThat(events.get(0).get("ip_prefix").asText()).isEqualTo("198.51.100.0/24");
        assertThat(events.get(1).get("via").asText()).isEqualTo("internal");
        assertThat(events.get(2).get("via").asText()).isEqualTo("proxy");
        assertThat(events.get(3).get("ip_prefix").asText()).isEqualTo("2001:db8:1234::/48");
        assertThat(events.get(3).get("via").asText()).isEqualTo("server");
        assertThat(events.get(3).get("ua").asText()).isEqualTo("python-httpx/0");
        assertThat(events.get(3).get("client").asText()).isEqualTo("other");
    }

    @Test
    void loginAndLogoutEvents() throws Exception {
        accessLog.login("SAINT", AccessLog.Channel.WEB, true, "20231234", new AccessLog.Profile("홍길동", "컴퓨터학부"));
        accessLog.login("LMS", AccessLog.Channel.MCP, false, null);
        MockHttpServletRequest logout = request("POST", "/api/auth/logout");
        logout.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/auth/logout");
        accessLog.request(logout, 200, 2);

        List<JsonNode> events = all();
        assertThat(events.get(0).get("type").asText()).isEqualTo("login");
        assertThat(events.get(0).get("provider").asText()).isEqualTo("saint");
        assertThat(events.get(0).get("user").asText()).isEqualTo("u:f8bbb7da574ced40");
        assertThat(events.get(1).get("outcome").asText()).isEqualTo("refused");
        assertThat(events.get(1).get("user").asText()).isEqualTo("anon");
        assertThat(events).extracting(e -> e.get("type").asText()).containsExactly("login", "login", "request", "logout");
        for (JsonNode event : events) {
            assertThat(fieldNames(event)).containsExactlyElementsOf(FIELDS);
        }
        assertThat(lines.list).allSatisfy(line -> assertThat(line.getFormattedMessage())
                .doesNotContain("홍길동").doesNotContain("컴퓨터학부").doesNotContain("20231234"));
        ArgumentCaptor<AccessEvent> rows = ArgumentCaptor.forClass(AccessEvent.class);
        verify(store, org.mockito.Mockito.times(4)).offer(rows.capture());
        assertThat(rows.getAllValues().get(0).name()).isEqualTo("홍길동");
        assertThat(rows.getAllValues().get(0).major()).isEqualTo("컴퓨터학부");
        assertThat(rows.getAllValues().get(1).studentId()).isNull();
    }

    @Test
    void mcpClientNamesAreBoundedAndCharacterRestricted() {
        assertThat(AccessLog.mcpClient("PlayMCP")).isEqualTo("playmcp");
        assertThat(AccessLog.mcpClient("Anthropic/ClaudeAI")).isEqualTo("anthropic/claudeai");
        assertThat(AccessLog.mcpClient("codex-mcp-client")).isEqualTo("codex-mcp-client");
        assertThat(AccessLog.mcpClient("Claude Desktop")).isEqualTo("claude_desktop");
        assertThat(AccessLog.mcpClient("x\"\n{\"kind\":1}")).matches("[a-z0-9._/-]{1,32}");
        assertThat(AccessLog.mcpClient("a".repeat(100))).hasSize(32);
        assertThat(AccessLog.mcpClient(" ")).isEqualTo("unknown");
        assertThat(AccessLog.mcpClient(null)).isEqualTo("unknown");
    }

    @Test
    void connectAndDisconnectNameTheClientAndTheRequestTheyCameFrom() throws Exception {
        MockHttpServletRequest connect = request("POST", "/mcp");
        connect.addHeader("User-Agent", "node");
        accessLog.mcpTransport(connect, "connect", "transport-1", "PlayMCP");
        MockHttpServletRequest disconnect = request("DELETE", "/mcp");
        disconnect.addHeader("Mcp-Session-Id", "transport-1");
        disconnect.addHeader("User-Agent", "node");
        accessLog.mcpTransport(disconnect, "disconnect", "transport-1", null);

        List<JsonNode> events = all();
        assertThat(events).extracting(e -> e.get("action").asText()).containsExactly("connect", "disconnect");
        assertThat(events).allSatisfy(event -> {
            assertThat(event.get("client").asText()).isEqualTo("playmcp");
            assertThat(event.get("session").asText()).matches("s:[0-9a-f]{16}");
            assertThat(event.get("ua").asText()).isEqualTo("node");
        });
        assertThat(events.get(0).get("session").asText()).isEqualTo(events.get(1).get("session").asText());
    }

    @Test
    void selfChosenUaAndTraceIdCannotCarryAStudentIdToTheShippedLine() throws Exception {
        MockHttpServletRequest request = request("GET", "/api/meals/today");
        request.addHeader("User-Agent", "20231234/1.0");
        request.addHeader("X-Forwarded-For", "203.0.113.9");
        request.setAttribute(AccessLog.REQUEST_ID_ATTRIBUTE, "20231234");
        accessLog.request(request, 200, 1);

        JsonNode event = only();
        assertThat(event.get("ua").asText()).isEqualTo("other");
        assertThat(event.get("rid").asText()).isEqualTo("none");
        assertThat(lines.list.get(0).getFormattedMessage()).doesNotContain("20231234");
    }

    @Test
    void anonymousWebSessionRefDoesNotDependOnTheFullAddress() throws Exception {
        // The ref is derived from the /24 that is already on the line, so the key cannot recover the full IP.
        for (String ip : List.of("198.51.100.77", "198.51.100.12", "198.51.101.77")) {
            MockHttpServletRequest request = request("GET", "/api/meals/today");
            request.addHeader("X-Forwarded-For", ip);
            request.addHeader("User-Agent", CHROME);
            accessLog.request(request, 200, 1);
        }
        List<JsonNode> events = all();
        assertThat(events.get(0).get("session").asText()).isEqualTo(events.get(1).get("session").asText());
        assertThat(events.get(0).get("session").asText()).isNotEqualTo(events.get(2).get("session").asText());
    }

    @Test
    void summariesComeFromClosedSets() {
        assertThat(AccessLog.uaSummary("Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 "
                + "(KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1")).isEqualTo("safari 18 ios");
        assertThat(AccessLog.uaSummary("Mozilla/5.0 (Windows NT 10.0) AppleWebKit/537.36 Chrome/131.0 Edg/131.0"))
                .isEqualTo("edge 131 windows");
        assertThat(AccessLog.uaSummary(null)).isEqualTo("none");
        assertThat(AccessLog.uaSummary("한글 클라이언트")).isEqualTo("other");
        assertThat(AccessLog.uaSummary("Claude-User")).isEqualTo("claude-user");
        assertThat(AccessLog.uaSummary("node/2023")).isEqualTo("node");
        assertThat(AccessLog.uaSummary("my-private-tool/1.0")).isEqualTo("other");
        assertThat(AccessLog.address("999.1.1.1")).isNull();
        assertThat(AccessLog.address("example.com")).isNull();
        assertThat(AccessLog.address("[::1]").getHostAddress()).isEqualTo("0:0:0:0:0:0:0:1");
        assertThat(AccessLog.ipPrefix(AccessLog.address("2001:db8:1234:5678::1"))).isEqualTo("2001:db8:1234::/48");
        assertThat(AccessLog.ipPrefix(null)).isEqualTo("none");
        assertThat(new AccessGeo("/nonexistent/city.mmdb", "").lookup(AccessLog.address("1.1.1.1")))
                .isEqualTo(AccessGeo.Geo.NONE);
        assertThat(AccessLog.action("tool\nname\"x")).isEqualTo("tool_name_x");
    }

    private static MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRemoteAddr("10.0.0.2");
        return request;
    }

    private JsonNode only() throws Exception {
        assertThat(lines.list).hasSize(1);
        return JSON.readTree(lines.list.get(0).getFormattedMessage());
    }

    private List<JsonNode> all() throws Exception {
        List<JsonNode> events = new ArrayList<>();
        for (ILoggingEvent line : lines.list) {
            events.add(JSON.readTree(line.getFormattedMessage()));
        }
        return events;
    }

    static List<String> fieldNames(JsonNode event) {
        List<String> names = new ArrayList<>();
        event.fieldNames().forEachRemaining(names::add);
        return names;
    }
}
