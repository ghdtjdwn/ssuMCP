package com.ssuai.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.io.ByteArrayInputStream;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.test.context.ActiveProfiles;

/** Real Tomcat: oversized /mcp and /api bodies, declared and chunked, get a 413 envelope. */
@ActiveProfiles("test")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "ssuai.security.max-request-body-bytes=2048",
            "ssuai.ratelimit.redis-enabled=false"
        })
class RequestBodyLimitIntegrationTests {

    @LocalServerPort
    private int port;

    @Autowired
    private List<FilterRegistrationBean<?>> registrations;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> post(String path, HttpRequest.BodyPublisher body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json,text/event-stream")
                .POST(body)
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void declaredOversizedMcpBodyIs413() throws Exception {
        HttpResponse<String> response = post("/mcp", BodyPublishers.ofByteArray(new byte[100_000]));
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body()).contains("PAYLOAD_TOO_LARGE");
    }

    @Test
    void chunkedOversizedMcpBodyIs413() throws Exception {
        HttpResponse<String> response = post("/mcp",
                BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[100_000]))));
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body()).contains("PAYLOAD_TOO_LARGE");
    }

    @Test
    void chunkedOversizedApiBodyIs413() throws Exception {
        HttpResponse<String> response = post("/api/chat",
                BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(new byte[100_000])));
        assertThat(response.statusCode()).isEqualTo(413);
    }

    @Test
    void smallInitializeStillWorks() throws Exception {
        HttpResponse<String> response = post("/mcp", BodyPublishers.ofString("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26",
                "capabilities":{},"clientInfo":{"name":"body-limit-test","version":"1"}}}
                """));
        assertThat(response.statusCode()).isEqualTo(200);
    }

    @Test
    void runsAfterAccessLogAndBeforeAuthCsrfAndRateLimit() {
        assertThat(orderOf("RequestBodyLimitFilter"))
                .isGreaterThan(orderOf("AccessLogFilter"))
                .isLessThan(orderOf("JwtAuthFilter"))
                .isLessThan(orderOf("CsrfOriginGuardFilter"))
                .isLessThan(orderOf("RateLimitFilter"));
    }

    private int orderOf(String filterSimpleName) {
        return registrations.stream()
                .filter(r -> r.getFilter().getClass().getSimpleName().equals(filterSimpleName))
                .findFirst().orElseThrow().getOrder();
    }
}
