package com.ssuai.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class McpTransportSessionQuotaFilterTests {

    private final McpTransportSessionLedger ledger = new McpTransportSessionLedger(1, Duration.ofHours(24));
    private final McpTransportSessionQuotaFilter filter =
            new McpTransportSessionQuotaFilter(ledger, new ObjectMapper(), 0);
    private int chainCalls;

    /** The transport: answers an initialize with a new session id. */
    private FilterChain transportCreating(String sessionId) {
        return (request, response) -> {
            chainCalls++;
            if (sessionId != null) {
                ((HttpServletResponse) response).setHeader("Mcp-Session-Id", sessionId);
            }
        };
    }

    private MockHttpServletRequest request(String method, String uri, String ip, String sessionId) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRemoteAddr(ip);
        if (sessionId != null) {
            request.addHeader("Mcp-Session-Id", sessionId);
        }
        return request;
    }

    private MockHttpServletResponse fire(MockHttpServletRequest request, String createdSessionId) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, transportCreating(createdSessionId));
        return response;
    }

    @Test
    void anAddressAtItsShareGets429AndNeverReachesTheTransport() throws Exception {
        assertThat(fire(request("POST", "/mcp", "1.1.1.1", null), "s1").getStatus()).isEqualTo(200);

        MockHttpServletResponse refused = fire(request("POST", "/mcp", "1.1.1.1", null), "s2");

        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("60");
        assertThat(refused.getContentAsString()).contains("RATE_LIMITED");
        assertThat(chainCalls).isEqualTo(1);
        // Another address is not affected.
        assertThat(fire(request("POST", "/mcp", "2.2.2.2", null), "s3").getStatus()).isEqualTo(200);
    }

    @Test
    void callsOnAnExistingSessionAreNeverRefused() throws Exception {
        fire(request("POST", "/mcp", "1.1.1.1", null), "s1");

        assertThat(fire(request("POST", "/mcp", "1.1.1.1", "s1"), null).getStatus()).isEqualTo(200);
        assertThat(fire(request("GET", "/mcp", "1.1.1.1", "s1"), null).getStatus()).isEqualTo(200);
    }

    @Test
    void deleteGivesTheSlotBack() throws Exception {
        fire(request("POST", "/mcp", "1.1.1.1", null), "s1");

        fire(request("DELETE", "/mcp", "1.1.1.1", "s1"), null);

        assertThat(fire(request("POST", "/mcp", "1.1.1.1", null), "s2").getStatus()).isEqualTo(200);
    }

    @Test
    void aDeleteTheTransportRefusedOrThatThrewClosesNothing() throws Exception {
        fire(request("POST", "/mcp", "1.1.1.1", null), "s1");

        MockHttpServletResponse notFound = new MockHttpServletResponse();
        filter.doFilter(request("DELETE", "/mcp", "1.1.1.1", "s1"), notFound,
                (req, res) -> ((HttpServletResponse) res).setStatus(404));
        try {
            filter.doFilter(request("DELETE", "/mcp", "1.1.1.1", "s1"), new MockHttpServletResponse(),
                    (req, res) -> {
                        throw new IllegalStateException("transport failed");
                    });
        } catch (Exception expected) {
            // the failure propagates; the slot must stay taken
        }

        assertThat(fire(request("POST", "/mcp", "1.1.1.1", null), "s2").getStatus()).isEqualTo(429);
    }

    @Test
    void aRequestThatOpensNoSessionTakesNoSlot() throws Exception {
        // A malformed body: the transport answers without a session id.
        fire(request("POST", "/mcp", "1.1.1.1", null), null);

        assertThat(fire(request("POST", "/mcp", "1.1.1.1", null), "s1").getStatus()).isEqualTo(200);
        assertThat(ledger.size()).isEqualTo(1);
    }

    @Test
    void percentEncodedMcpPathIsTheSamePathAndOtherPathsAreLeftAlone() throws Exception {
        fire(request("POST", "/mcp", "1.1.1.1", null), "s1");

        assertThat(fire(request("POST", "/%6Dcp", "1.1.1.1", null), "s2").getStatus()).isEqualTo(429);
        assertThat(fire(request("POST", "/api/notices", "1.1.1.1", null), null).getStatus()).isEqualTo(200);
    }
}
