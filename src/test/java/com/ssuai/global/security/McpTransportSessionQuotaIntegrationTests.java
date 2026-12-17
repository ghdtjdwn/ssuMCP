package com.ssuai.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

/** Real Tomcat and the real MCP transport: one address holds at most its share of sessions. */
@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "ssuai.ratelimit.mcp-sessions-per-ip=2",
            "ssuai.ratelimit.redis-enabled=false"
        })
class McpTransportSessionQuotaIntegrationTests {

    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
            "capabilities":{},"clientInfo":{"name":"session-quota-test","version":"1"}}}
            """;

    @LocalServerPort
    private int port;

    @Autowired
    private MeterRegistry meterRegistry;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpRequest.Builder mcp() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json,text/event-stream");
    }

    private HttpResponse<String> initialize() throws Exception {
        return client.send(mcp().POST(BodyPublishers.ofString(INITIALIZE)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void thirdSessionFromOneAddressIsRefusedUntilOneIsClosed() throws Exception {
        HttpResponse<String> first = initialize();
        HttpResponse<String> second = initialize();
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(second.statusCode()).isEqualTo(200);
        String firstSession = first.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(meterRegistry.get("mcp.transport.sessions").gauge().value()).isEqualTo(2.0);

        HttpResponse<String> third = initialize();
        assertThat(third.statusCode()).isEqualTo(429);
        assertThat(third.body()).contains("RATE_LIMITED");

        // A call on a session that is already open still works at the cap.
        HttpResponse<String> ping = client.send(mcp().header("Mcp-Session-Id", firstSession)
                .POST(BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ping.statusCode()).isEqualTo(200);

        HttpResponse<String> deleted = client.send(mcp().header("Mcp-Session-Id", firstSession).DELETE().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(deleted.statusCode()).isLessThan(400);
        assertThat(initialize().statusCode()).isEqualTo(200);
    }
}
