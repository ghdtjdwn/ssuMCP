package com.ssuai.global.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class CsrfOriginGuardFilterTests {

    private static final String ALLOWED = "https://ssuai.vercel.app";

    private final CsrfOriginGuardFilter filter =
            new CsrfOriginGuardFilter(Set.of(ALLOWED), new ObjectMapper());

    private static MockHttpServletRequest request(String method, String uri) {
        return new MockHttpServletRequest(method, uri);
    }

    // --- covered endpoint: Origin decision ---------------------------------

    @Test
    void allowedOriginOnCoveredPostPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/auth/refresh");
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    void foreignOriginOnCoveredPostIsForbidden() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/auth/refresh");
        request.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull(); // chain not invoked
        assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(response.getContentAsString()).contains("CSRF_ORIGIN_NOT_ALLOWED");
    }

    @Test
    void rejectedRequestLogUsesFixedMetadataWithoutControlCharacters() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(CsrfOriginGuardFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletRequest request = request(
                    "POST", "/api/chat\r\nforged=route\u0000");
            request.addHeader(HttpHeaders.ORIGIN, "https://evil.example\r\nforged=origin\u0000");

            filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

            assertThat(appender.list).hasSize(1);
            assertThat(appender.list.getFirst().getFormattedMessage())
                    .isEqualTo("event=csrf_origin_rejected route=/api/** source=ORIGIN")
                    .doesNotContain("\r", "\n", "\u0000", "evil.example", "forged");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void foreignOriginOnExchangeEndpointIsForbidden() throws Exception {
        // POST /api/auth/exchange (ADR 0095) is not on the CSRF-exempt list, so it
        // is guarded exactly like /api/auth/refresh above.
        MockHttpServletRequest request = request("POST", "/api/auth/exchange");
        request.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(response.getContentAsString()).contains("CSRF_ORIGIN_NOT_ALLOWED");
    }

    @Test
    void allowedOriginOnExchangeEndpointPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/auth/exchange");
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    // --- covered endpoint: neither Origin nor Referer ----------------------

    @Test
    void noOriginNoRefererOnCoveredPostPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/auth/refresh");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    // --- covered endpoint: Referer fallback (no Origin) --------------------

    @Test
    void matchingRefererWithoutOriginPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/chat");
        // Path + no explicit port must normalize to the allowed origin.
        request.addHeader(HttpHeaders.REFERER, ALLOWED + "/dashboard");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    void foreignRefererWithoutOriginIsForbidden() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/chat");
        request.addHeader(HttpHeaders.REFERER, "https://evil.example/attack");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
    }

    @Test
    void originTakesPrecedenceOverReferer() throws Exception {
        // Allowed Origin + foreign Referer → Origin wins → pass.
        MockHttpServletRequest request = request("POST", "/api/chat");
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED);
        request.addHeader(HttpHeaders.REFERER, "https://evil.example/x");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    // --- method exclusion ---------------------------------------------------

    @Test
    void getRequestIsNotFiltered() {
        MockHttpServletRequest request = request("GET", "/api/auth/me");
        request.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        assertThat(filter.shouldNotFilter(request)).isTrue();
    }

    // --- path exclusion: identity-provider callbacks ------------------------

    @Test
    void mcpAuthLibraryCallbackIsExcludedEvenWithForeignOrigin() {
        MockHttpServletRequest request = request("POST", "/api/mcp/auth/library/callback");
        request.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        assertThat(filter.shouldNotFilter(request)).isTrue();
    }

    @Test
    void coveredApiPathIsNotExcluded() {
        MockHttpServletRequest request = request("POST", "/api/library/reservations/confirm");
        assertThat(filter.shouldNotFilter(request)).isFalse();
    }

    @Test
    void otherMcpAuthPathIsNotExcluded() {
        // Exact-path exemption (not prefix): a future write endpoint added under
        // /api/mcp/auth/ must NOT be silently CSRF-exempt.
        MockHttpServletRequest request = request("POST", "/api/mcp/auth/some-future-write");
        assertThat(filter.shouldNotFilter(request)).isFalse();
    }

    // --- path coverage: cookie-capable web-session endpoint -----------------

    @Test
    void mcpAuthWebSessionWithForeignOriginIsForbidden() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/mcp/auth/web-session");
        request.addHeader(HttpHeaders.ORIGIN, "https://evil.example");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNull();
        assertThat(response.getStatus()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(response.getContentAsString()).contains("CSRF_ORIGIN_NOT_ALLOWED");
    }

    @Test
    void mcpAuthWebSessionWithAllowedOriginPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/mcp/auth/web-session");
        request.addHeader(HttpHeaders.ORIGIN, ALLOWED);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    void mcpAuthWebSessionWithoutOriginOrRefererPasses() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/mcp/auth/web-session");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    // --- MCP sign-in warning page "continue" post ----------------------------

    private static final String SELF = "https://ssumcp.example";

    private final CsrfOriginGuardFilter selfAwareFilter =
            new CsrfOriginGuardFilter(Set.of(ALLOWED), SELF, new ObjectMapper());

    private int postStatus(String uri, String header, String value) throws Exception {
        MockHttpServletRequest request = request("POST", uri);
        request.addHeader(header, value);
        MockHttpServletResponse response = new MockHttpServletResponse();
        selfAwareFilter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void mcpSignInConfirmFromTheBackendsOwnPagePasses() throws Exception {
        assertThat(postStatus("/api/mcp/auth/saint/start", HttpHeaders.ORIGIN, SELF)).isEqualTo(200);
        assertThat(postStatus("/api/mcp/auth/lms/start", HttpHeaders.ORIGIN, SELF)).isEqualTo(200);
        assertThat(postStatus("/api/mcp/auth/lms/start", HttpHeaders.REFERER, SELF + "/api/mcp/auth/lms/start?state=s"))
                .isEqualTo(200);
    }

    @Test
    void crossSiteAutoSubmittedMcpSignInConfirmIsForbidden() throws Exception {
        assertThat(postStatus("/api/mcp/auth/saint/start", HttpHeaders.ORIGIN, "https://evil.example"))
                .isEqualTo(403);
        assertThat(postStatus("/api/mcp/auth/lms/start", HttpHeaders.ORIGIN, "https://evil.example"))
                .isEqualTo(403);
        // A no-referrer page makes the browser send the opaque origin.
        assertThat(postStatus("/api/mcp/auth/saint/start", HttpHeaders.ORIGIN, "null")).isEqualTo(403);
    }

    // The edge answers with Referrer-Policy: no-referrer, so our own page's form may arrive
    // with "Origin: null"; only the browser-set Sec-Fetch-Site tells it from a cross-site one.
    @Test
    void sameOriginConfirmWithOpaqueOriginPassesOnlyOnTheConfirmPaths() throws Exception {
        assertThat(opaqueOriginStatus("/api/mcp/auth/saint/start", "same-origin")).isEqualTo(200);
        assertThat(opaqueOriginStatus("/api/mcp/auth/lms/start", "same-origin")).isEqualTo(200);
        assertThat(opaqueOriginStatus("/api/mcp/auth/saint/start", "cross-site")).isEqualTo(403);
        assertThat(opaqueOriginStatus("/api/mcp/auth/saint/start", "same-site")).isEqualTo(403);
        assertThat(opaqueOriginStatus("/api/auth/refresh", "same-origin")).isEqualTo(403);
    }

    @Test
    void percentEncodedSpellingOfAnExemptPathIsStillTheSamePath() throws Exception {
        // Handlers match the decoded path, so the guard must too.
        assertThat(postStatus("/api/mcp/auth/saint/star%74", HttpHeaders.ORIGIN, SELF)).isEqualTo(200);
        assertThat(postStatus("/api/auth/refres%68", HttpHeaders.ORIGIN, "https://evil.example")).isEqualTo(403);
    }

    private int opaqueOriginStatus(String uri, String fetchSite) throws Exception {
        MockHttpServletRequest request = request("POST", uri);
        request.addHeader(HttpHeaders.ORIGIN, "null");
        request.addHeader("Sec-Fetch-Site", fetchSite);
        MockHttpServletResponse response = new MockHttpServletResponse();
        selfAwareFilter.doFilter(request, response, new MockFilterChain());
        return response.getStatus();
    }

    @Test
    void theBackendsOwnOriginIsAcceptedOnlyOnTheSignInConfirmPaths() throws Exception {
        assertThat(postStatus("/api/auth/refresh", HttpHeaders.ORIGIN, SELF)).isEqualTo(403);
        assertThat(postStatus("/api/mcp/auth/web-session", HttpHeaders.ORIGIN, SELF)).isEqualTo(403);
        assertThat(postStatus("/api/mcp/auth/library/start", HttpHeaders.ORIGIN, SELF)).isEqualTo(403);
    }

    // --- origin normalization ----------------------------------------------

    @Test
    void toOriginStripsPathAndKeepsNoPortWhenAbsent() {
        assertThat(CsrfOriginGuardFilter.toOrigin("https://ssuai.vercel.app/dashboard"))
                .isEqualTo("https://ssuai.vercel.app");
    }

    @Test
    void toOriginKeepsExplicitPort() {
        assertThat(CsrfOriginGuardFilter.toOrigin("http://localhost:3000/auth/return"))
                .isEqualTo("http://localhost:3000");
    }

    @Test
    void toOriginReturnsNullForMalformedOrSchemeless() {
        assertThat(CsrfOriginGuardFilter.toOrigin("not a url")).isNull();
        assertThat(CsrfOriginGuardFilter.toOrigin("/relative/path")).isNull();
    }

    @Test
    void matchedRouteReturnsOnlyStaticBuckets() {
        assertThat(CsrfOriginGuardFilter.matchedRoute("/api/auth/refresh"))
                .isEqualTo("/api/auth/**");
        assertThat(CsrfOriginGuardFilter.matchedRoute("/api/lms/exports/id/download"))
                .isEqualTo("/api/lms/**");
        assertThat(CsrfOriginGuardFilter.matchedRoute("/api/unknown\r\nforged"))
                .isEqualTo("/api/**");
    }
}
