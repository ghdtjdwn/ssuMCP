package com.ssuai.domain.lms.connector;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsCookieHandler;
import com.ssuai.domain.auth.lms.LmsCookieJar;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

/**
 * One endpoint-call HTTP context backed by the canonical LMS cookie jar.
 * Every response, including trusted manual redirects, is merged back into
 * {@link LmsSessionStore}; no connector owns an independent long-lived cookie snapshot.
 */
final class LmsHttpSession {

    private static final Logger log = LoggerFactory.getLogger(LmsHttpSession.class);

    private static final int MAX_ATTEMPTS = 2;

    private final ObjectMapper objectMapper;
    private final LmsSessionStore sessionStore;
    private LmsCookies snapshot;
    private final Duration timeout;
    private final LmsCookieHandler cookieHandler;
    private final HttpClient client;
    private final LmsUpstreamLimiter limiter;

    LmsHttpSession(
            ObjectMapper objectMapper,
            LmsSessionStore sessionStore,
            LmsCookies snapshot,
            Duration timeout,
            String initialUrl) {
        this(objectMapper, sessionStore, snapshot, timeout, initialUrl, LmsUpstreamLimiter.unlimited());
    }

    LmsHttpSession(
            ObjectMapper objectMapper,
            LmsSessionStore sessionStore,
            LmsCookies snapshot,
            Duration timeout,
            String initialUrl,
            LmsUpstreamLimiter limiter) {
        this.limiter = limiter;
        this.objectMapper = objectMapper;
        this.sessionStore = sessionStore;
        this.snapshot = snapshot;
        this.timeout = timeout;
        URI initialUri = URI.create(initialUrl);
        LmsCookieJar jar = snapshot.cookieJarPayload() == null || snapshot.cookieJarPayload().isBlank()
                ? LmsCookieJar.fromLegacyHeader(snapshot.rawCookieHeader(), initialUri)
                : LmsCookieJar.fromSerialized(snapshot.cookieJarPayload());
        this.cookieHandler = new LmsCookieHandler(jar);
        this.client = HttpClient.newBuilder()
                .cookieHandler(cookieHandler)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    JsonNode getJson(String url, boolean bearerRequired) {
        String body = getText(url, bearerRequired);
        try {
            return objectMapper.readTree(body);
        } catch (IOException exception) {
            throw new ConnectorParseException(exception);
        }
    }

    String getText(String url, boolean bearerRequired) {
        URI target = URI.create(url);
        assertTrusted(target);
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(target)
                    .header("Accept", "application/json")
                    .header("Referer", origin(url) + "/")
                    .timeout(timeout)
                    .GET();
            if (bearerRequired) {
                String bearer = cookieHandler.jar().valueFor(target, "xn_api_token");
                if (bearer == null || bearer.isBlank()) {
                    throw new LmsSessionExpiredException("LMS bearer credential is missing");
                }
                // The stored session can outlive the token (its TTL slides on every call), and the
                // upstream answers an expired token with HTTP 400, not 401 (seen 2026-12-02) — which
                // would be reported as a protocol change instead of asking the user to sign in again.
                if (LmsCookies.isExpiredJwt(bearer, Instant.now())) {
                    throw new LmsSessionExpiredException("LMS bearer credential has expired");
                }
                builder.header("Authorization", "Bearer " + bearer);
            }
            try {
                acquire();
                HttpResponse<String> response = sendFollowingTrustedRedirects(
                        builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                persistCookies();
                if (response.statusCode() >= 500 && attempt < MAX_ATTEMPTS) {
                    continue;
                }
                classify(response.statusCode(), response.uri(), response.body(), response.headers()
                        .firstValue("content-type").orElse(""));
                return response.body();
            } catch (IOException exception) {
                if (attempt == MAX_ATTEMPTS) {
                    throw new ConnectorUnavailableException(exception);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new ConnectorUnavailableException(exception);
            }
        }
        throw new ConnectorUnavailableException();
    }

    void download(String url, java.io.OutputStream destination) {
        URI target = URI.create(url);
        assertTrusted(target);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(target)
                .timeout(timeout)
                .GET()
                .build();
        try {
            acquire();
            HttpResponse<InputStream> response = sendFollowingTrustedRedirects(
                    request, HttpResponse.BodyHandlers.ofInputStream());
            persistCookies();
            classify(response.statusCode(), response.uri(), null,
                    response.headers().firstValue("content-type").orElse(""));
            try (InputStream input = response.body()) {
                input.transferTo(destination);
            }
        } catch (IOException exception) {
            throw new ConnectorUnavailableException(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ConnectorUnavailableException(exception);
        }
    }

    HttpClient client() {
        return client;
    }

    /** One request token for this session's owner; also taken before requests made outside this class. */
    void acquire() {
        limiter.acquire(snapshot.sessionKey());
    }

    /** A Canvas REST page: the JSON body and the next page from the {@code Link} header, if any. */
    record CanvasPage(JsonNode body, String nextUrl) {}

    /**
     * GET on the Canvas REST API ({@code /api/v1}) with the session cookies only. The body is read
     * up to {@code maxBytes} (a larger one is {@link LmsResponseTooLargeException}) and Canvas'
     * {@code while(1);} anti-hijacking prefix for cookie-authenticated requests is removed. A
     * rejection (401/403 or a login page) is {@link LmsCanvasRejectedException}, not an expired
     * session: whether Canvas accepts the server's cookies is a separate question (ADR 0105).
     */
    /**
     * The only use of the stored Canvas web session (ADR 0106): a GET of a Canvas REST read path.
     * There is deliberately no other method that sends the session with a body or another verb.
     */
    CanvasPage getCanvasJson(String url, long maxBytes) {
        URI target = URI.create(url);
        assertTrusted(target);
        if (target.getPath() == null || !target.getPath().startsWith("/api/v1/")) {
            throw new LmsApiException("Only Canvas REST read paths are allowed", 400);
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(target)
                .header("Accept", "application/json")
                .header("Referer", origin(url) + "/")
                .timeout(timeout)
                .GET()
                .build();
        try {
            acquire();
            HttpResponse<InputStream> response = sendFollowingTrustedRedirects(
                    request, HttpResponse.BodyHandlers.ofInputStream());
            persistCookies();
            byte[] bytes;
            try (InputStream input = response.body()) {
                bytes = input.readNBytes((int) Math.min(Integer.MAX_VALUE - 1, maxBytes + 1));
            }
            if (bytes.length > maxBytes) {
                throw new LmsResponseTooLargeException();
            }
            String body = new String(bytes, StandardCharsets.UTF_8);
            int status = response.statusCode();
            String contentType = response.headers().firstValue("content-type").orElse("");
            if (status == 401 || status == 403 || status == 404) {
                logRejected(status, response.uri());
            }
            if (status == 401 || status == 403) {
                // Canvas' answer to a known user without rights to this item (unpublished, hidden);
                // a session Canvas does not know gets "user authorization required" instead.
                throw new LmsCanvasRejectedException(
                        body.toLowerCase(Locale.ROOT).contains("user not authorized to perform that action"));
            }
            if (status == 404) {
                throw new LmsApiException("Canvas resource not found", 404);
            }
            try {
                classify(status, response.uri(), body, contentType);
            } catch (LmsSessionExpiredException loginPage) {
                throw new LmsCanvasRejectedException();
            }
            String json = body.stripLeading();
            if (json.startsWith("while(1);")) {
                json = json.substring("while(1);".length());
            }
            return new CanvasPage(objectMapper.readTree(json), nextLink(response.headers().allValues("link")));
        } catch (IOException exception) {
            throw new ConnectorUnavailableException(exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ConnectorUnavailableException(exception);
        }
    }

    private String nextLink(List<String> linkHeaders) {
        for (String header : linkHeaders) {
            for (String part : header.split(",")) {
                if (part.contains("rel=\"next\"")) {
                    int open = part.indexOf('<');
                    int close = part.indexOf('>', open + 1);
                    if (open >= 0 && close > open) {
                        String next = part.substring(open + 1, close).trim();
                        // Only follow pagination back to a trusted LMS origin.
                        return cookieHandler.jar().permits(URI.create(next)) ? next : null;
                    }
                }
            }
        }
        return null;
    }

    LmsCookies cookies() {
        return snapshot;
    }

    private void persistCookies() {
        if (sessionStore == null || snapshot.sessionKey() == null) {
            return;
        }
        snapshot = sessionStore.mergeCookieJar(snapshot, cookieHandler.jar().serialize());
    }

    private static void classify(int status, URI finalUri, String body, String contentType) {
        if (status < 200 || status >= 300) {
            logRejected(status, finalUri);
        }
        if (status == 401 || status == 403) {
            throw new LmsSessionExpiredException("LMS authentication was rejected");
        }
        if (status == 429) {
            throw new ConnectorRateLimitedException(Duration.ofSeconds(30), null);
        }
        if (status >= 500) {
            throw new ConnectorUnavailableException();
        }
        if (status < 200 || status >= 300) {
            throw new LmsApiException("LMS upstream protocol error (HTTP " + status + ")", status);
        }
        String path = finalUri == null ? "" : finalUri.getPath().toLowerCase(Locale.ROOT);
        String normalized = body == null ? "" : body.stripLeading().toLowerCase(Locale.ROOT);
        boolean html = contentType.toLowerCase(Locale.ROOT).contains("text/html")
                || normalized.startsWith("<!doctype html")
                || normalized.startsWith("<html");
        if (html) {
            boolean login = path.contains("login") || path.contains("auth") || path.contains("sso")
                    || normalized.contains("login") || normalized.contains("로그인")
                    || normalized.contains("smartid");
            if (login) {
                throw new LmsSessionExpiredException("LMS login page returned instead of API data");
            }
            throw new ConnectorParseException();
        }
    }

    /** Status and endpoint class only: ids become {id}, no query, never the body (ADR 0105). */
    private static void logRejected(int status, URI uri) {
        String endpoint = uri == null ? "-" : uri.getHost() + (uri.getPath() == null ? ""
                : uri.getPath().replaceAll("/\\d+(?=/|$)", "/{id}"));
        log.warn("lms upstream non-success: status={} endpoint={}", status, endpoint);
    }

    private void assertTrusted(URI target) {
        if (!cookieHandler.jar().permits(target)) {
            throw new LmsApiException("LMS request origin is not trusted", 400);
        }
    }

    private <T> HttpResponse<T> sendFollowingTrustedRedirects(
            HttpRequest initial, HttpResponse.BodyHandler<T> bodyHandler)
            throws IOException, InterruptedException {
        HttpRequest request = initial;
        for (int hop = 0; hop <= 10; hop++) {
            HttpResponse<T> response = client.send(request, bodyHandler);
            if (response.statusCode() / 100 != 3) {
                return response;
            }
            String location = response.headers().firstValue("location").orElse(null);
            if (location == null || location.isBlank()) {
                return response;
            }
            URI target = request.uri().resolve(location);
            if (!cookieHandler.jar().permits(target)) {
                persistCookies();
            }
            assertTrusted(target);
            closeRedirectBody(response.body());
            request = HttpRequest.newBuilder()
                    .uri(target)
                    .header("Accept", "application/json")
                    .header("Referer", request.uri().getScheme() + "://"
                            + request.uri().getAuthority() + "/")
                    .timeout(timeout)
                    .GET()
                    .build();
        }
        throw new LmsApiException("LMS redirect limit exceeded", 502);
    }

    private static void closeRedirectBody(Object body) {
        if (body instanceof InputStream input) {
            try {
                input.close();
            } catch (IOException ignored) {
                // The redirect has already been rejected or superseded.
            }
        }
    }

    private static String origin(String url) {
        URI uri = URI.create(url);
        return uri.getScheme() + "://" + uri.getAuthority();
    }
}
