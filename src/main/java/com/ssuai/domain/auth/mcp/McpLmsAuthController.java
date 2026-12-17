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
import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsLoginProfile;
import com.ssuai.domain.auth.lms.LmsSsoService;
import com.ssuai.global.access.AccessLog;
import com.ssuai.global.exception.LmsAuthFailedException;
import com.ssuai.global.observability.AuthMetrics;

/**
 * MCP auth flow for LMS (Task 18 Slice B). Same shape as {@link McpSaintAuthController}.
 *
 * <p>GET /api/mcp/auth/lms/start?state=...   → warning page (state not consumed)
 * <p>POST /api/mcp/auth/lms/start (form: state) → the page's "continue": redirect to SmartID
 * <p>GET /api/mcp/auth/lms/callback?sToken=...&sIdno=...&state=... → link LMS provider
 *
 * <p>sToken/sIdno/state raw values are never logged.
 */
@RestController
@RequestMapping("/api/mcp/auth/lms")
public class McpLmsAuthController {

    private static final Logger log = LoggerFactory.getLogger(McpLmsAuthController.class);
    private static final String INVALID_STATE = "인증 요청이 만료되었거나 유효하지 않습니다. start_auth를 다시 호출해주세요.";

    private final LmsSsoService lmsSsoService;
    private final McpAuthService mcpAuthService;
    private final McpAuthUrlFactory urlFactory;
    private final AuthProperties authProperties;
    private final McpProviderCredentialService credentialService;
    private final AuthMetrics authMetrics;
    private final LmsLoginProfile loginProfile;
    private final McpLinkCookie linkCookie;

    public McpLmsAuthController(
            LmsSsoService lmsSsoService,
            McpAuthService mcpAuthService,
            McpAuthUrlFactory urlFactory,
            AuthProperties authProperties,
            McpProviderCredentialService credentialService,
            AuthMetrics authMetrics,
            LmsLoginProfile loginProfile,
            McpLinkCookie linkCookie) {
        this.lmsSsoService = lmsSsoService;
        this.mcpAuthService = mcpAuthService;
        this.urlFactory = urlFactory;
        this.authProperties = authProperties;
        this.credentialService = credentialService;
        this.authMetrics = authMetrics;
        this.loginProfile = loginProfile;
        this.linkCookie = linkCookie;
    }

    /** Shows the "did you ask for this?" warning; never redirects and never consumes the state. */
    @GetMapping("/start")
    public ResponseEntity<String> start(@RequestParam String state) {
        if (!pendingLmsState(state)) {
            return McpCallbackPages.completion(false, INVALID_STATE);
        }
        return McpCallbackPages.confirm("LMS", "/api/mcp/auth/lms/start", state);
    }

    /** The warning page's "continue" form post: leaves for SmartID as GET /start did before. */
    @PostMapping("/start")
    public ResponseEntity<String> confirm(@RequestParam String state) {
        if (!pendingLmsState(state)) {
            return McpCallbackPages.completion(false, INVALID_STATE);
        }
        authMetrics.start(McpProviderType.LMS, AuthMetrics.Channel.MCP);
        String callbackUrl = urlFactory.buildCallbackUrl(McpProviderType.LMS, state);
        String encoded = URLEncoder.encode(callbackUrl, StandardCharsets.UTF_8);
        URI smartIdUrl = URI.create(
                authProperties.getSmartidSsoUrl() + "?apiReturnUrl=" + encoded);
        return ResponseEntity.status(HttpStatus.FOUND).location(smartIdUrl)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, linkCookie.issue(McpProviderType.LMS, state).toString())
                .build();
    }

    // Read-only: the callback still consumes the state and checks provider, owner session and revision.
    private boolean pendingLmsState(String state) {
        boolean pending = mcpAuthService.peekState(state)
                .filter(entry -> entry.provider() == McpProviderType.LMS)
                .isPresent();
        if (!pending) {
            log.warn("mcp lms start: state invalid or expired");
        }
        return pending;
    }

    @GetMapping("/callback")
    public ResponseEntity<String> callback(
            @RequestParam(required = false) String sToken,
            @RequestParam(required = false) String sIdno,
            @RequestParam(required = false) String state,
            @CookieValue(name = McpLinkCookie.LMS, required = false) String link) {
        try {
            return complete(sToken, sIdno, state, link);
        } catch (RuntimeException exception) {
            // Every normal exit is counted in completionPage; an exception is still a failed login.
            authMetrics.result(McpProviderType.LMS, AuthMetrics.Channel.MCP, false);
            throw exception;
        }
    }

    private ResponseEntity<String> complete(String sToken, String sIdno, String state, String link) {

        // Same SmartID double-? quirk as McpSaintAuthController.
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
            log.warn("mcp lms callback: warning page not confirmed in this browser reason={}", refusal);
            return completionPage(false, McpCallbackPages.UNCONFIRMED);
        }

        McpAuthStateEntry entry = mcpAuthService.consumeState(state).orElse(null);
        if (entry == null) {
            McpAuthStateStore.Use previous = mcpAuthService.previousCallback(state).orElse(null);
            if (previous != null) {
                log.info("mcp lms callback: state already used outcome={}", previous);
                return McpCallbackPages.repeated(previous);
            }
            log.warn("mcp lms callback: state invalid or expired");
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
        if (entry.provider() != McpProviderType.LMS) {
            log.warn("mcp lms callback: provider mismatch expected=LMS actual={}", entry.provider());
            return completionPage(false, "잘못된 인증 요청입니다. provider가 일치하지 않습니다.");
        }
        if (sIdno == null || sIdno.isBlank()) {
            log.warn("mcp lms callback: sIdno missing session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "학번 정보를 받지 못했습니다. 다시 시도해주세요.");
        }
        if (mcpAuthService.find(entry.mcpSessionId().value()).isEmpty()) {
            log.warn("mcp lms callback: owner session invalidated session={}",
                    entry.mcpSessionId().fingerprint());
            return completionPage(false, "MCP 세션이 만료되었거나 로그아웃되었습니다. start_auth를 다시 호출해주세요.");
        }

        String credentialKey = McpCredentialNamespace.generate();
        McpProviderLink previousLink = mcpAuthService.find(entry.mcpSessionId().value())
                .flatMap(session -> session.provider(McpProviderType.LMS))
                .orElse(null);
        LmsCookies cookies;
        try {
            cookies = lmsSsoService.authenticateForSession(
                    sToken, sIdno, credentialKey);
        } catch (LmsAuthFailedException e) {
            log.info("mcp lms callback: auth failed session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "LMS 로그인에 실패했습니다. 다시 시도해주세요.");
        } catch (Exception e) {
            log.warn("mcp lms callback: unexpected error session={}", entry.mcpSessionId().fingerprint());
            return completionPage(false, "로그인 중 오류가 발생했습니다. 다시 시도해주세요.");
        }

        if (!mcpAuthService.linkProviderIfCurrentAttempt(
                entry.mcpSessionId(), McpProviderType.LMS,
                credentialKey, entry.authRevision())) {
            credentialService.invalidate(McpProviderType.LMS, credentialKey);
            log.warn("mcp lms callback: stale authentication refused session={}",
                    entry.mcpSessionId().fingerprint());
            return completionPage(false, "인증 요청이 로그아웃 또는 새 요청으로 취소되었습니다. start_auth를 다시 호출해주세요.");
        }
        credentialService.invalidate(previousLink);
        log.debug("mcp lms callback: linked session={}", entry.mcpSessionId().fingerprint());
        mcpAuthService.finishCallback(entry.state(), true);
        return completionPage(true, "LMS 로그인 완료. MCP 클라이언트로 돌아가 다시 요청하세요.",
                sIdno, entry.mcpSessionId().value(), loginProfile.of(cookies));
    }

    // Every callback exit goes through here, so it is the one place to count the result.
    private ResponseEntity<String> completionPage(boolean success, String message) {
        return completionPage(success, message, null, null, null);
    }

    private ResponseEntity<String> completionPage(boolean success, String message, String studentId,
            String mcpSessionId, AccessLog.Profile profile) {
        authMetrics.result(McpProviderType.LMS, AuthMetrics.Channel.MCP, success, studentId, mcpSessionId,
                profile);
        return McpCallbackPages.completion(success, message);
    }
}
