package com.ssuai.domain.auth.lms;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.lms.LmsCanvasWebLogin.Outcome;
import com.ssuai.global.exception.LmsAuthFailedException;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * LMS auth after SmartID SSO.
 *
 * <p>Phase 1 — GET {@code lms.ssu.ac.kr/xn-sso/gw-cb.php?sToken=&sIdno=}
 * with the one-shot SmartID tokens. gw-cb.php validates with SmartID,
 * issues LMS session cookies, and 302-redirects to the Canvas auth callback.
 * We do NOT auto-follow the redirect so the 302's Set-Cookie and Location
 * headers are captured.
 *
 * <p>Phase 2 — GET the gw-cb.php Location when present, with a dashboard URL
 * fallback for older flows.
 *
 * <p>Phase 3 — visit {@code canvas.ssu.ac.kr/learningx/login/from_cc?result=}
 * with the SmartID result value captured from phase 1. Canvas issues its own
 * session cookies including {@code xn_api_token} (JWT, 2h TTL),
 * {@code _legacy_normandy_session}, and {@code _normandy_session}. These are
 * the auth credentials the {@code RealLmsAssignmentsConnector} sends to the
 * Canvas API.
 *
 * <p>Both sets of cookies are merged and stored encrypted in
 * {@link LmsSessionStore} keyed by {@code sIdno} (= ssuAI studentId).
 * The TTL is bound by the shorter of the two cookie lifetimes; the
 * store default of 2h matches the {@code xn_api_token} JWT expiry.
 *
 * <p>Canvas web session (ADR 0106, {@code ssuai.lms.canvas-session-enabled}): the attempt first
 * calls {@code gw.php?cvs_lgn=true} so that SmartID's result leads to Canvas' own login, which
 * {@link LmsCanvasWebLogin} completes. Any deviation leaves exactly the LearningX login above.
 */
@Service
public class LmsSsoService {

    private static final Logger log = LoggerFactory.getLogger(LmsSsoService.class);

    private final LmsSsoProperties properties;
    private final LmsSessionStore sessionStore;
    private final LmsCanvasWebLogin canvasLogin;
    private final MeterRegistry meters;

    public LmsSsoService(LmsSsoProperties properties, LmsSessionStore sessionStore, MeterRegistry meters) {
        this.properties = properties;
        this.sessionStore = sessionStore;
        this.canvasLogin = new LmsCanvasWebLogin(properties);
        this.meters = meters;
    }

    public LmsCookies authenticate(String sToken, String sIdno) {
        return authenticateForSession(sToken, sIdno, null);
    }

    /** Stores the canonical cookie jar under an exact MCP owner when supplied, and returns it. */
    public LmsCookies authenticateForSession(String sToken, String sIdno, String ownerSessionKey) {
        LmsCookies cookies = signOn(sToken, sIdno);
        store(cookies, sIdno, ownerSessionKey);
        return cookies;
    }

    /**
     * The upstream part of a login. It stores nothing, so a caller can run it on a thread it may
     * cancel and keep {@link #store} on its own thread, where no cancellation reaches the write.
     */
    public LmsCookies signOn(String sToken, String sIdno) {
        if (sToken == null || sToken.isBlank()) {
            throw new LmsAuthFailedException("sToken is required");
        }
        if (sIdno == null || sIdno.isBlank()) {
            throw new LmsAuthFailedException("sIdno is required");
        }

        LmsCookieJar jar = LmsCookieJar.empty(allowedOrigins());
        LmsCookieHandler cookieHandler = new LmsCookieHandler(jar);

        HttpClient sessionClient = HttpClient.newBuilder()
                .cookieHandler(cookieHandler)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.getTimeout())
                .build();

        // Phase 0 (ADR 0106): start the attempt as a Canvas login; false keeps today's flow.
        Outcome canvasOutcome = Outcome.DISABLED;
        boolean canvasLoginStarted = false;
        long canvasDeadline = System.nanoTime() + properties.getCanvasSessionBudget().toNanos();
        if (properties.isCanvasSessionEnabled()) {
            canvasLoginStarted = canvasLogin.start(sessionClient, jar, canvasDeadline);
            canvasOutcome = canvasLoginStarted ? canvasOutcome : Outcome.START_FAILED;
        }

        // Phase 1: gw-cb.php → lms session cookies
        String location = callGwCallback(sessionClient, cookieHandler, sToken, sIdno, jar);
        log.info("lms auth phase1 cookies: {}", getCookieNames(jar));
        log.info("lms auth phase1 redirect: {}",
                location != null ? sanitizeRedirectLocation(location) : "(none)");

        if (canvasLoginStarted) {
            canvasOutcome = canvasLogin.finish(sessionClient, jar, location, canvasDeadline);
        }
        // The Canvas login keeps the interrupt flag and returns: a cancelled sign-on stops here and
        // is not counted as a Canvas failure.
        stopIfCancelled();
        recordCanvasOutcome(canvasOutcome);
        // The Canvas login already obtained xn_api_token on success and on most deviations; when it
        // did not, the result from gw-cb completes the LearningX login exactly as before.
        if (!canvasLoginStarted || !hasCookie(jar, "xn_api_token")) {
            completeLearningXLogin(sessionClient, jar, location, sIdno);
        }
        log.info("lms auth final cookies: {}", getCookieNames(jar));

        if (!hasCookie(jar, "xn_api_token")) {
            log.warn("lms auth missing xn_api_token: cookies={}", getCookieNames(jar));
            throw new LmsAuthFailedException("xn_api_token not issued");
        }

        // A cancelled sign-on returns no cookies: an interrupted thread that went on to the session
        // store stored nothing and made the pool replace about eight connections (ADR 0110).
        stopIfCancelled();
        return new LmsCookies(jar.compatibilityHeader(), null, 0L, jar.serialize());
    }

    public void store(LmsCookies cookies, String sIdno, String ownerSessionKey) {
        String credentialKey = ownerSessionKey == null || ownerSessionKey.isBlank()
                ? sIdno.trim()
                : ownerSessionKey;
        sessionStore.putForSession(credentialKey, sIdno.trim(), cookies);
    }

    private static void stopIfCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new LmsAuthFailedException("lms sign-on interrupted");
        }
    }

    private void recordCanvasOutcome(Outcome outcome) {
        meters.counter("lms.canvas.session", "outcome", outcome.name().toLowerCase(Locale.ROOT)).increment();
        if (outcome == Outcome.ESTABLISHED || outcome == Outcome.DISABLED) {
            log.info("lms canvas session: outcome={}", outcome);
        } else {
            log.warn("lms canvas session not established: outcome={}", outcome);
        }
    }

    private void completeLearningXLogin(HttpClient sessionClient, LmsCookieJar jar, String location, String sIdno) {
        String canvasStartUrl = location != null && !location.isBlank()
                ? location
                : properties.getCanvasBaseUrl() + "/learningx/dashboard?user_login="
                        + URLEncoder.encode(sIdno.trim(), StandardCharsets.UTF_8);

        // Phase 2: follow gw-cb.php redirect or fallback dashboard.
        fetchCanvasDashboard(sessionClient, canvasStartUrl, jar);
        log.info("lms auth phase2 cookies: {}", getCookieNames(jar));

        // Phase 3: the LearningX from_cc endpoint issues xn_api_token in the live browser flow.
        String resultParam = extractResultParam(location);
        if (resultParam != null && !resultParam.isBlank()) {
            String fromCcUrl = properties.getCanvasBaseUrl()
                    + "/learningx/login/from_cc?result="
                    + URLEncoder.encode(resultParam, StandardCharsets.UTF_8);
            fetchCanvasDashboard(sessionClient, fromCcUrl, jar);
            log.info("lms auth phase3 from_cc cookies: {}", getCookieNames(jar));
        } else {
            log.warn("lms auth phase1 missing result param; from_cc skipped");
        }

        // Phase 4: diagnostic fallback for older flows that still issue the token from dashboard.
        if (!hasCookie(jar, "xn_api_token")) {
            String canvasDashboardUrl = properties.getCanvasBaseUrl()
                    + "/learningx/dashboard?user_login="
                    + URLEncoder.encode(sIdno.trim(), StandardCharsets.UTF_8);
            fetchCanvasDashboard(sessionClient, canvasDashboardUrl, jar);
        }
    }

    /**
     * gw-cb reads sToken/sIdno from the Cookie header. They go in one header together with the
     * jar's own cookies for the LMS host (the Canvas-login marker from phase 0) and are never put
     * in the jar, so they are not stored.
     */
    private String callGwCallback(
            HttpClient sessionClient, LmsCookieHandler cookieHandler, String sToken, String sIdno, LmsCookieJar jar) {
        String url = properties.getGwCallbackUrl()
                + "?sToken=" + URLEncoder.encode(sToken, StandardCharsets.UTF_8)
                + "&sIdno=" + URLEncoder.encode(sIdno, StandardCharsets.UTF_8);
        URI uri = URI.create(url);
        requireTrusted(jar, uri);
        String tokens = "sToken=" + sToken + "; sIdno=" + sIdno;
        String jarCookies = jar.cookieHeader(uri);
        HttpRequest request;
        try {
            request = gwCallbackRequest(uri, jarCookies.isBlank() ? tokens : jarCookies + "; " + tokens);
        } catch (IllegalArgumentException unusableJarCookie) {
            // nothing was sent yet: go on exactly as without the Canvas-login marker
            request = gwCallbackRequest(uri, tokens);
        }
        // A client without the cookie handler, so this request carries exactly one Cookie header.
        HttpClient plainClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(properties.getTimeout())
                .build();
        try {
            HttpResponse<Void> response = plainClient.send(request, HttpResponse.BodyHandlers.discarding());
            cookieHandler.put(uri, response.headers().map());
            return response.headers().firstValue("location")
                    .filter(value -> !value.isBlank())
                    .map(value -> URI.create(url).resolve(value).toString())
                    .orElse(null);
        } catch (IOException exception) {
            throw new LmsAuthFailedException("gw-cb.php io error", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new LmsAuthFailedException("gw-cb.php interrupted", exception);
        }
    }

    private HttpRequest gwCallbackRequest(URI uri, String cookieHeader) {
        return HttpRequest.newBuilder()
                .uri(uri)
                .header("Cookie", cookieHeader)
                .timeout(properties.getTimeout())
                .GET()
                .build();
    }

    private void fetchCanvasDashboard(HttpClient sessionClient, String startUrl, LmsCookieJar jar) {
        String url = startUrl;
        for (int hop = 0; hop <= 10; hop++) {
            URI uri = URI.create(url);
            requireTrusted(jar, uri);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(uri)
                    .header("Referer", "https://lms.ssu.ac.kr/")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                            + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")
                    .timeout(properties.getTimeout())
                    .GET()
                    .build();
            try {
                HttpResponse<Void> response = sessionClient.send(request, HttpResponse.BodyHandlers.discarding());
                int status = response.statusCode();
                if (status / 100 == 2) {
                    return;
                }
                if (status / 100 == 3) {
                    String location = response.headers().firstValue("location").orElse(null);
                    if (location == null || location.isBlank()) {
                        return;
                    }
                    url = URI.create(url).resolve(location).toString();
                    continue;
                }
                return;
            } catch (IOException exception) {
                throw new LmsAuthFailedException("canvas dashboard io error", exception);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new LmsAuthFailedException("canvas dashboard interrupted", exception);
            }
        }
    }

    private List<String> allowedOrigins() {
        return List.of(properties.getGwCallbackUrl(), properties.getCanvasBaseUrl(), properties.getCommonsBaseUrl());
    }

    private static void requireTrusted(LmsCookieJar jar, URI uri) {
        if (!jar.permits(uri)) {
            throw new LmsAuthFailedException("LMS redirect origin is not trusted");
        }
    }

    private static String getCookieNames(LmsCookieJar jar) {
        return java.util.Arrays.stream(jar.compatibilityHeader().split(";"))
                .map(String::trim).map(value -> value.split("=", 2)[0])
                .filter(value -> !value.isBlank()).collect(Collectors.joining(","));
    }

    private static boolean hasCookie(LmsCookieJar jar, String name) {
        return java.util.Arrays.stream(jar.compatibilityHeader().split(";"))
                .map(String::trim).anyMatch(value -> value.startsWith(name + "="));
    }

    private static String extractResultParam(String redirectLocation) {
        if (redirectLocation == null || redirectLocation.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = URI.create(redirectLocation);
        } catch (IllegalArgumentException exception) {
            return null;
        }
        String query = uri.getRawQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "result".equals(pair.substring(0, eq))) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String sanitizeRedirectLocation(String location) {
        return location.replaceAll("(?i)(token|sToken|result)=[^&]*", "$1=REDACTED");
    }
}

