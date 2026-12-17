package com.ssuai.domain.auth.mcp;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.saint.SaintSsoService;
import com.ssuai.domain.auth.saint.UsaintAuthResult;
import com.ssuai.global.access.AccessLog;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.observability.AuthMetrics;

/**
 * MCP auth flow for u-SAINT (Task 18 Slice B).
 *
 * <p>GET /api/mcp/auth/saint/start?state=...
 *   Shows a warning page (the link may have been sent by someone else) without consuming the state.
 * <p>POST /api/mcp/auth/saint/start (form: state)
 *   The warning page's same-origin "continue" post. Redirects the browser to SmartID with our
 *   callback URL embedded; the state is forwarded so the callback can correlate the MCP session.
 *
 * <p>GET /api/mcp/auth/saint/callback?sToken=...&sIdno=...&state=...
 *   SmartID redirects here after the user logs in. Consumes the one-time state,
 *   authenticates with u-SAINT, links the provider session, and returns a plain
 *   HTML completion page (no JWT issued — this is an MCP-only flow).
 *
 * <p>Security:
 * <ul>
 *   <li>sToken / sIdno are never logged.
 *   <li>state token raw value is never logged.
 *   <li>studentId (principalKey) is stored in the MCP session but not echoed in HTML.
 *   <li>Callback HTML never contains upstream cookies, tokens, or session ids.
 * </ul>
 */
@RestController
@RequestMapping("/api/mcp/auth/saint")
public class McpSaintAuthController {

    private static final Logger log = LoggerFactory.getLogger(McpSaintAuthController.class);
    private static final String INVALID_STATE = "인증 요청이 만료되었거나 유효하지 않습니다. start_auth를 다시 호출해주세요.";

    private final SaintSsoService saintSsoService;
    private final McpAuthService mcpAuthService;
    private final McpAuthUrlFactory urlFactory;
    private final AuthProperties authProperties;
    private final McpProviderCredentialService credentialService;
    private final AuthMetrics authMetrics;
    private final McpLinkCookie linkCookie;

    public McpSaintAuthController(
            SaintSsoService saintSsoService,
            McpAuthService mcpAuthService,
            McpAuthUrlFactory urlFactory,
            AuthProperties authProperties,
            McpProviderCredentialService credentialService,
            AuthMetrics authMetrics,
            McpLinkCookie linkCookie) {
        this.saintSsoService = saintSsoService;
        this.mcpAuthService = mcpAuthService;
        this.urlFactory = urlFactory;
        this.authProperties = authProperties;
        this.credentialService = credentialService;
        this.authMetrics = authMetrics;
        this.linkCookie = linkCookie;
    }

    /** Shows the "did you ask for this?" warning; never redirects and never consumes the state. */
    @GetMapping("/start")
    public ResponseEntity<String> start(@RequestParam String state) {
        if (!pendingSaintState(state)) {
            return McpCallbackPages.completion(false, INVALID_STATE);
        }
        return McpCallbackPages.confirm("u-SAINT", "/api/mcp/auth/saint/start", state);
    }

    /** The warning page's "continue" form post: leaves for SmartID as GET /start did before. */
    @PostMapping("/start")
    public ResponseEntity<String> confirm(@RequestParam String state) {
        if (!pendingSaintState(state)) {
            return McpCallbackPages.completion(false, INVALID_STATE);
        }
        authMetrics.start(McpProviderType.SAINT, AuthMetrics.Channel.MCP);
        String callbackUrl = urlFactory.buildCallbackUrl(McpProviderType.SAINT, state);
        String encoded = URLEncoder.encode(callbackUrl, StandardCharsets.UTF_8);
        URI smartIdUrl = URI.create(
                authProperties.getSmartidSsoUrl() + "?apiReturnUrl=" + encoded);
        return ResponseEntity.status(HttpStatus.FOUND).location(smartIdUrl)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, linkCookie.issue(McpProviderType.SAINT, state).toString())
                .build();
    }

    // Read-only: the callback still consumes the state and checks provider, owner session and revision.
    private boolean pendingSaintState(String state) {
        boolean pending = mcpAuthService.peekState(state)
                .filter(entry -> entry.provider() == McpProviderType.SAINT)
                .isPresent();
        if (!pending) {
            log.warn("mcp saint start: state invalid or expired");
        }
        return pending;
    }

    @GetMapping("/callback")
    public ResponseEntity<String> callback(
            @RequestParam(required = false) String sToken,
            @RequestParam(required = false) String sIdno,
            @RequestParam(required = false) String state,
            @CookieValue(name = McpLinkCookie.SAINT, required = false) String link) {
        try {
            return complete(sToken, sIdno, state, link);
        } catch (RuntimeException exception) {
            // Every normal exit is counted in completionPage; an exception is still a failed login.
            authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, false);
            throw exception;
        }
    }

    private ResponseEntity<String> complete(String sToken, String sIdno, String state, String link) {

        // SmartID appends ?sToken=...&sIdno=... with ? instead of & when our URL already
        // contains ?state=..., so state param becomes "<uuid>?sToken=<token>" and sToken is null.
        if (state != null && state.contains("?")) {
            int q = state.indexOf('?');
            String suffix = state.substring(q + 1);
            state = state.substring(0, q);
            for (String pair : suffix.split("&")) {
                String[] parts = pair.split("=", 2);
                if (parts.length == 2) {
                    if ("sToken".equals(parts[0]) && sToken == null) {
                        sToken = parts[1];
                    }
                    if ("sIdno".equals(parts[0]) && sIdno == null) {
                        sIdno = parts[1];
                    }
                }
            }
        }

        // Before the state is consumed or an earlier outcome shown: only the browser that confirmed it may use it.
        String refusal = McpLinkCookie.refusal(link, state);
        if (refusal != null) {
            log.warn("mcp saint callback: warning page not confirmed in this browser reason={}", refusal);
            return completionPage(false, McpCallbackPages.UNCONFIRMED);
        }

        McpAuthStateEntry entry = mcpAuthService.consumeState(state).orElse(null);
        if (entry == null) {
            McpAuthStateStore.Use previous = mcpAuthService.previousCallback(state).orElse(null);
            if (previous != null) {
                log.info("mcp saint callback: state already used outcome={}", previous);
                return McpCallbackPages.repeated(previous);
            }
            log.warn("mcp saint callback: state invalid or expired");
            return completionPage(false, INVALID_STATE);
        }
        try {
            return linkConsumed(entry, sToken, sIdno);
        } finally {
            // Settles every failure exit below; a success recorded before it is kept.
            mcpAuthService.finishCallback(entry.state(), false);
        }
    }

    private ResponseEntity<String> linkConsumed(McpAuthStateEntry entry, String sToken, String sIdno) {
        if (entry.provider() != McpProviderType.SAINT) {
            log.warn("mcp saint callback: provider mismatch expected=SAINT actual={}", entry.provider());
            return completionPage(false, "잘못된 인증 요청입니다. provider가 일치하지 않습니다.");
        }
        if (mcpAuthService.find(entry.mcpSessionId().value()).isEmpty()) {
            log.warn("mcp saint callback: owner session invalidated session={}",
                    entry.mcpSessionId().fingerprint());
            return completionPage(false, "MCP 세션이 만료되었거나 로그아웃되었습니다. start_auth를 다시 호출해주세요.");
        }

        String credentialKey = McpCredentialNamespace.generate();
        UsaintAuthResult confirmed;
        McpProviderLink previousLink = mcpAuthService.find(entry.mcpSessionId().value())
                .flatMap(session -> session.provider(McpProviderType.SAINT))
                .orElse(null);
        try {
            confirmed = saintSsoService.authenticateForSession(sToken, sIdno, credentialKey);
        } catch (SaintAuthFailedException e) {
            log.info("mcp saint callback: auth failed session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "u-SAINT 로그인에 실패했습니다. 다시 시도해주세요.");
        } catch (SaintPortalUnavailableException e) {
            log.warn("mcp saint callback: portal unavailable session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "u-SAINT 서버에 접속할 수 없습니다. 잠시 후 AI 도구에서 연결을 다시 요청해주세요.");
        } catch (Exception e) {
            log.warn("mcp saint callback: unexpected error session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "로그인 중 오류가 발생했습니다. 다시 시도해주세요.");
        }

        if (!mcpAuthService.linkProviderIfCurrentAttempt(
                entry.mcpSessionId(), McpProviderType.SAINT,
                credentialKey, entry.authRevision())) {
            credentialService.invalidate(McpProviderType.SAINT, credentialKey);
            log.warn("mcp saint callback: stale authentication refused session={}",
                    entry.mcpSessionId().fingerprint());
            return completionPage(false, "인증 요청이 로그아웃 또는 새 요청으로 취소되었습니다. start_auth를 다시 호출해주세요.");
        }
        credentialService.invalidate(previousLink);
        log.debug("mcp saint callback: linked session={}", entry.mcpSessionId().fingerprint());
        mcpAuthService.finishCallback(entry.state(), true);

        return completionPage(true, "u-SAINT 로그인 완료. MCP 클라이언트로 돌아가 다시 요청하세요.",
                confirmed, entry.mcpSessionId().value());
    }

    // Every callback exit goes through here, so it is the one place to count the result.
    private ResponseEntity<String> completionPage(boolean success, String message) {
        return completionPage(success, message, null, null);
    }

    private ResponseEntity<String> completionPage(boolean success, String message, UsaintAuthResult confirmed,
            String mcpSessionId) {
        authMetrics.result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, success,
                confirmed == null ? null : confirmed.studentId(), mcpSessionId,
                confirmed == null ? null : new AccessLog.Profile(confirmed.name(), confirmed.major()));
        return McpCallbackPages.completion(success, message);
    }
}
