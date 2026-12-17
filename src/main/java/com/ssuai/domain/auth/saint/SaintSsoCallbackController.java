package com.ssuai.domain.auth.saint;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ssuai.domain.auth.AuthExchangeCodeStore;
import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.WebLoginState;
import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSsoService;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.user.entity.Student;
import com.ssuai.domain.user.service.StudentService;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.observability.AuthMetrics;

/**
 * u-SAINT SSO entry + callback (Task 14). Implements the redirect-callback
 * pattern from ADR 0014: the browser is sent to SmartID with our backend's
 * own URL as {@code apiReturnUrl}, so SmartID 302s back here with
 * {@code sToken} + {@code sIdno} in the query string. Same origin, no SOP
 * dance.
 *
 * <p>This controller never sees the user's SSU password — SmartID handles
 * that on its own login page. The one-shot tokens received here are
 * consumed inside {@link SaintSsoService#authenticate(String, String)}
 * and discarded; only the resulting identity leaves the method.
 *
 * <p>Since ADR 0095 (Fix B) this controller never sets the refresh cookie
 * itself and never 302-redirects — see {@link #htmlRedirect(URI)}. Every
 * response, success or error, is a plain 200 + JS navigation to the
 * frontend's {@code /auth/return} page; the success case carries a
 * one-time exchange code in the query string instead of a cookie.
 */
@RestController
@RequestMapping("/api/auth/saint")
public class SaintSsoCallbackController {

    private static final Logger log = LoggerFactory.getLogger(SaintSsoCallbackController.class);

    private final SaintSsoService saintSsoService;
    private final LmsSsoService lmsSsoService;
    private final StudentService studentService;
    private final AuthExchangeCodeStore authExchangeCodeStore;
    private final AuthProperties authProperties;
    private final AuthMetrics authMetrics;
    private final String frontendOrigin;
    private final Duration lmsSsoWait;

    public SaintSsoCallbackController(
            SaintSsoService saintSsoService,
            LmsSsoService lmsSsoService,
            StudentService studentService,
            AuthExchangeCodeStore authExchangeCodeStore,
            AuthProperties authProperties,
            AuthMetrics authMetrics,
            @Value("${ssuai.frontend.origin:}") String frontendOrigin,
            @Value("${ssuai.auth.lms-sso-wait:30s}") Duration lmsSsoWait) {
        if (frontendOrigin == null || frontendOrigin.isBlank()) {
            throw new IllegalStateException(
                    "ssuai.frontend.origin (env: SSUAI_FRONTEND_ORIGIN) must be set; "
                            + "the SSO callback cannot 302 the user back to the frontend without it.");
        }
        String apiBaseUrl = authProperties.getApiBaseUrl();
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new IllegalStateException(
                    "ssuai.auth.api-base-url (env: SSUAI_API_BASE_URL) must be set; "
                            + "SmartID needs an absolute apiReturnUrl. A blank value yields "
                            + "the relative path /api/auth/saint/sso-callback, which SmartID "
                            + "resolves against its own host and the callback never reaches us.");
        }
        this.saintSsoService = saintSsoService;
        this.lmsSsoService = lmsSsoService;
        this.studentService = studentService;
        this.authExchangeCodeStore = authExchangeCodeStore;
        this.authProperties = authProperties;
        this.authMetrics = authMetrics;
        this.frontendOrigin = frontendOrigin;
        this.lmsSsoWait = lmsSsoWait;
    }

    @GetMapping("/sso-init")
    public ResponseEntity<Void> ssoInit(@RequestParam(required = false) String state) {
        String callback = authProperties.getApiBaseUrl() + "/api/auth/saint/sso-callback";
        if (authProperties.isWebLoginStateRequired()) {
            if (state == null || state.isBlank()) {
                // The link was followed before the login page's script ran: the page starts again.
                return ResponseEntity.status(HttpStatus.FOUND)
                        .location(URI.create(frontendOrigin + "/auth/login?restart=1")).build();
            }
            if (!WebLoginState.wellFormed(state)) {
                return ResponseEntity.status(HttpStatus.FOUND)
                        .location(frontendReturn("error", "login_restart")).build();
            }
            callback += "?state=" + state;
        }
        authMetrics.start(McpProviderType.SAINT, AuthMetrics.Channel.WEB);
        String encoded = URLEncoder.encode(callback, StandardCharsets.UTF_8);
        URI redirect = URI.create(
                authProperties.getSmartidSsoUrl() + "?apiReturnUrl=" + encoded);
        return ResponseEntity.status(HttpStatus.FOUND).location(redirect).build();
    }

    @GetMapping("/sso-callback")
    public ResponseEntity<String> ssoCallback(
            @RequestParam(name = "sToken", required = false) String rawToken,
            @RequestParam(name = "sIdno", required = false) String rawIdno,
            @RequestParam(required = false) String state) {
        // Always untangled: a login started before the switch was turned off still returns with a state.
        WebLoginState.Return returned = WebLoginState.untangle(state, rawToken, rawIdno);
        String sToken = returned.sToken();
        String sIdno = returned.sIdno();
        boolean required = authProperties.isWebLoginStateRequired();
        if (required && !WebLoginState.wellFormed(returned.state())) {
            // Before the one-shot SmartID token is spent on a login no browser could redeem.
            log.warn("event=web_login_callback_refused reason={}", state == null ? "no_state" : "bad_state");
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.WEB, false);
            return htmlRedirect(frontendReturn("error", "login_restart"));
        }
        String loginState = required ? returned.state() : null;
        try {
            UsaintAuthResult identity = saintSsoService.authenticate(sToken, sIdno);
            Student student = studentService.upsertOnLogin(
                    identity.studentId(),
                    identity.name(),
                    identity.major(),
                    identity.enrollmentStatus());

            // Best-effort LMS auth with the same one-shot SmartID tokens.
            // LMS uses an identical sToken/sIdno flow (lms.ssu.ac.kr/xn-sso/gw-cb.php).
            // A failure here must never block the ssuAI login — the user still gets
            // a valid exchange code; only LMS-specific cards degrade.
            lmsSignOn(sToken, sIdno);

            String code = authExchangeCodeStore.issue(student.getStudentId(), loginState);
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.WEB, true, identity.studentId(), null);
            return htmlRedirect(frontendReturn("code", code));
        } catch (SaintAuthFailedException exception) {
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.WEB, false);
            log.info("saint sso-callback auth failed: {}", exception.getMessage());
            return htmlRedirect(frontendReturn("error", "auth_failed"));
        } catch (SaintPortalUnavailableException exception) {
            log.warn("saint sso-callback portal unavailable: {}", exception.getMessage());
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.WEB, false);
            return htmlRedirect(frontendReturn("error", "portal_unavailable"));
        } catch (Exception exception) {
            // Catch-all so the user is always returned to the frontend with
            // an actionable error, never left on a backend 5xx page.
            log.warn("saint sso-callback unknown failure", exception);
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.WEB, false);
            return htmlRedirect(frontendReturn("error", "unknown"));
        }
    }

    /**
     * The LMS login is several upstream requests, each with its own limit, so a stalled LMS held
     * the user on a blank page for tens of seconds. Past the wait it is stopped and skipped like
     * any other LMS failure: a login that finished after this response would not reach the web
     * session the browser creates next. Only the upstream requests run on the thread that can be
     * stopped; the session is stored on this thread, so stopping never interrupts a database write.
     */
    private void lmsSignOn(String sToken, String sIdno) {
        Map<String, String> logContext = MDC.getCopyOfContextMap();
        FutureTask<LmsCookies> lms = new FutureTask<>(() -> {
            if (logContext != null) {
                MDC.setContextMap(logContext);
            }
            return lmsSsoService.signOn(sToken, sIdno);
        });
        Thread.ofVirtual().name("lms-sso").start(lms);
        try {
            lmsSsoService.store(lms.get(lmsSsoWait.toMillis(), TimeUnit.MILLISECONDS), sIdno, null);
        } catch (TimeoutException slow) {
            lms.cancel(true);
            log.info("saint sso-callback: LMS auth skipped (no result within {})", lmsSsoWait);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Error error) {
                log.warn("saint sso-callback: LMS auth skipped after an error", error);
            } else {
                log.info("saint sso-callback: LMS auth skipped ({})", failed.getCause().getMessage());
            }
        } catch (InterruptedException interrupted) {
            lms.cancel(true);
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error storeFailed) {
            log.warn("saint sso-callback: LMS session not stored", storeFailed);
        }
    }

    private URI frontendReturn(String key, String value) {
        return URI.create(frontendOrigin + "/auth/return?" + key + "="
                + URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    // Returns a plain 200 that forwards the browser to the frontend via a JS
    // navigation (NOT a redirect, NOT a meta-refresh, and — since ADR 0095 —
    // NEVER carrying a Set-Cookie). This uniform 200+JS shape for every single
    // callback response (success AND error) is deliberate: the earlier design
    // (ADR 0074 login-cookie follow-up) tried to ride the refresh cookie out on
    // this same response, betting on a 200 surviving whatever proxy sat in front
    // of it — a bet that lost in the field. The frontend's own callback-relay
    // proxy misparsed the joined Set-Cookie header (it collided with Traefik's
    // appended session-affinity cookie) and its redirect branch never copied
    // cookies at all, so the refresh cookie never reliably reached the browser.
    // Fix B removes the cookie from this response entirely: on success the
    // browser is handed a one-time exchange code in the URL instead
    // (`?code=...`), which the frontend POSTs same-origin to
    // `/api/auth/exchange` — a plain non-redirect 200 response, the delivery
    // path already proven to carry Set-Cookie reliably. Because no callback
    // response carries a cookie anymore, no redirect/cache transformation
    // applied by any proxy in front of this endpoint can ever strip one again.
    private static ResponseEntity<String> htmlRedirect(URI location) {
        String raw = location.toString();
        String htmlAttr = raw.replace("&", "&amp;").replace("\"", "&quot;");
        String jsStr = raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003C");
        String html = "<!DOCTYPE html><html><head><meta charset=\"UTF-8\"><title>ssuAI</title>"
                + "<script>location.replace(\"" + jsStr + "\");</script>"
                + "</head><body><a href=\"" + htmlAttr + "\">계속하기</a></body></html>";
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.CONTENT_TYPE, "text/html; charset=UTF-8")
                .body(html);
    }
}
