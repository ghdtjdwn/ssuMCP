package com.ssuai.global.security;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import com.ssuai.global.response.ApiResponse;
import com.ssuai.global.response.ErrorResponse;

/**
 * Per-IP request throttling on abuse-prone endpoints.
 *
 * <h2>What it protects</h2>
 * <ul>
 *   <li>{@code POST /api/library/login} — password brute-force against
 *       oasis.ssu.ac.kr, and the upstream WAF could block our shared egress IP
 *       for abnormal login volume.</li>
 *   <li>{@code POST /api/chat} — LLM cost-exhaustion (every request can fan out
 *       to a paid provider).</li>
 *   <li>{@code POST/GET /mcp} — anonymous tool-call floods and long-lived
 *       Streamable HTTP SSE connections.</li>
 *   <li>{@code GET /api/auth/saint|lms/sso-callback} — anyone can send made-up tokens and each
 *       request is a sign-in at the school; a refusal redirects to the failed sign-in page.</li>
 *   <li>{@code GET /api/library/seats/events} — open seat streams per IP, so one address cannot
 *       take the whole stream cap.</li>
 * </ul>
 *
 * <h2>Why a servlet filter (not {@code @RestControllerAdvice})</h2>
 * <p>Like {@link CsrfOriginGuardFilter}, this runs <em>outside</em> the Spring
 * MVC dispatcher, so an exception thrown here would never reach the
 * {@code @RestControllerAdvice}. We therefore write the {@code 429} response
 * inline, mirroring the CSRF guard: a JSON {@link ApiResponse} error envelope
 * plus a {@code Retry-After} header. The {@code RATE_LIMITED} code is built
 * inline (no new {@code ErrorCode} enum entry needed).</p>
 *
 * <h2>Limits</h2>
 * <p>Generous by design — this stops abuse, it must not lock out a normal user
 * clicking around. Defaults live in {@link RateLimitProperties}
 * ({@code ssuai.ratelimit.*}) and are tunable per environment. The limiter is
 * per-IP (see {@link ClientIpResolver}, which resolves the client from a
 * trusted-hop position in {@code X-Forwarded-For}) and, in production,
 * Redis-shared across pods via {@link SharedIpRateLimiter} with a per-pod
 * fallback. The plain
 * per-pod {@link IpRateLimiter} still exists as that fallback and as the
 * simple local limiter {@link #forRules} builds for tests.</p>
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /** Trusted proxy hop default used by the legacy (test-only) local-limiter factory. */
    private static final int DEFAULT_TRUSTED_PROXY_COUNT = 1;

    /**
     * A single (path, limiter) rule. {@code limiter} may be {@code null} for a rule that only bounds
     * concurrency. {@code streamLimiter}, when set, additionally bounds the long-lived listening GET
     * streams per IP. {@code filtersGet} applies the rule to GET as well as POST.
     * {@code refusalRedirect}, when set, answers a refusal with a redirect to that page instead of
     * a JSON 429, for routes a browser reaches by top-level navigation.
     */
    record Rule(String path, RateLimiterGate limiter, RequestConcurrencyLimiter concurrencyLimiter,
            RequestConcurrencyLimiter streamLimiter, boolean filtersGet, String refusalRedirect) {
        Rule(String path, RateLimiterGate limiter) {
            this(path, limiter, null, null, false, null);
        }
    }

    private final List<Rule> rules;
    private final ObjectMapper objectMapper;
    private final int trustedProxyCount;
    private final long mcpAsyncLeaseTimeoutMillis;

    RateLimitFilter(
            List<Rule> rules,
            ObjectMapper objectMapper,
            int trustedProxyCount,
            Duration mcpAsyncLeaseTimeout) {
        this.rules = List.copyOf(rules);
        this.objectMapper = objectMapper;
        this.trustedProxyCount = trustedProxyCount;
        if (mcpAsyncLeaseTimeout == null || mcpAsyncLeaseTimeout.isZero()
                || mcpAsyncLeaseTimeout.isNegative() || mcpAsyncLeaseTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("mcpAsyncLeaseTimeout must be at least 1ms");
        }
        this.mcpAsyncLeaseTimeoutMillis = mcpAsyncLeaseTimeout.toMillis();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        Rule rule = matchingRule(request);
        if (rule == null) {
            return true;
        }
        if ("POST".equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        // Streamable HTTP permits GET to hold an SSE stream open. DELETE must remain available
        // so clients can terminate sessions even after exhausting their request budget.
        return !("GET".equalsIgnoreCase(request.getMethod()) && rule.filtersGet());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        Rule rule = matchingRule(request);
        if (rule == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientIp = ClientIpResolver.resolve(request, trustedProxyCount);
        if (rule.limiter() != null) {
            IpRateLimiter.Outcome outcome = rule.limiter().tryAcquire(clientIp);
            if (!outcome.allowed()) {
                reject(response, outcome.retryAfterSeconds(), rule, "rate");
                return;
            }
        }

        RequestConcurrencyLimiter concurrencyLimiter = rule.concurrencyLimiter();
        if (concurrencyLimiter == null) {
            filterChain.doFilter(request, response);
            return;
        }
        RequestConcurrencyLimiter streamLimiter =
                "GET".equalsIgnoreCase(request.getMethod()) ? rule.streamLimiter() : null;
        if (streamLimiter != null && !streamLimiter.tryAcquire(clientIp)) {
            reject(response, 1L, rule, "concurrency");
            return;
        }
        if (!concurrencyLimiter.tryAcquire(clientIp)) {
            if (streamLimiter != null) {
                streamLimiter.release(clientIp);
            }
            reject(response, 1L, rule, "concurrency");
            return;
        }
        filterWithConcurrencyLease(
                request,
                response,
                filterChain,
                () -> {
                    concurrencyLimiter.release(clientIp);
                    if (streamLimiter != null) {
                        streamLimiter.release(clientIp);
                    }
                },
                // Other streams (seat SSE) keep the timeout their own emitter set.
                isMcpPath(rule.path()) ? mcpAsyncLeaseTimeoutMillis : 0L);
    }

    private Rule matchingRule(HttpServletRequest request) {
        // The decoded path handlers are matched on: with the raw URI, "/%6Dcp" reached /mcp unlimited.
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        for (Rule rule : rules) {
            if (path.equals(rule.path())
                    || ("/mcp".equals(rule.path()) && path.startsWith("/mcp/"))) {
                return rule;
            }
        }
        return null;
    }

    private static boolean isMcpPath(String path) {
        return path != null && (path.equals("/mcp") || path.startsWith("/mcp/"));
    }

    private static void filterWithConcurrencyLease(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain,
            Runnable release,
            long asyncLeaseTimeoutMillis) throws IOException, ServletException {
        AtomicBoolean released = new AtomicBoolean();
        Runnable releaseOnce = () -> {
            if (released.compareAndSet(false, true)) {
                release.run();
            }
        };
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (!request.isAsyncStarted()) {
                releaseOnce.run();
            } else {
                AsyncListener listener = new AsyncListener() {
                    @Override
                    public void onComplete(AsyncEvent event) {
                        releaseOnce.run();
                    }

                    @Override
                    public void onTimeout(AsyncEvent event) {
                        releaseOnce.run();
                    }

                    @Override
                    public void onError(AsyncEvent event) {
                        releaseOnce.run();
                    }

                    @Override
                    public void onStartAsync(AsyncEvent event) {
                        try {
                            AsyncContext asyncContext = event.getAsyncContext();
                            if (asyncLeaseTimeoutMillis > 0) {
                                asyncContext.setTimeout(asyncLeaseTimeoutMillis);
                            }
                            asyncContext.addListener(this);
                        } catch (IllegalStateException alreadyCompleted) {
                            releaseOnce.run();
                        }
                    }
                };
                try {
                    AsyncContext asyncContext = request.getAsyncContext();
                    // The MCP SDK explicitly creates WebMVC SSE responses with
                    // Duration.ZERO. Override that infinite servlet timeout so a
                    // dead idle connection cannot retain this in-process lease
                    // forever. Synchronous initialize responses never enter here.
                    if (asyncLeaseTimeoutMillis > 0) {
                        asyncContext.setTimeout(asyncLeaseTimeoutMillis);
                    }
                    asyncContext.addListener(listener);
                } catch (IllegalStateException alreadyCompleted) {
                    // The async response completed between isAsyncStarted() and listener
                    // registration. Release synchronously; releaseOnce makes this race safe.
                    releaseOnce.run();
                }
            }
        }
    }

    private void reject(
            HttpServletResponse response,
            long retryAfterSeconds,
            Rule rule,
            String limitKind) throws IOException {
        // The route comes from the static rule configuration, never the raw
        // request URI. Client IP and attacker-controlled path data (query tokens included) are
        // omitted. limitKind (rate | concurrency) says which check refused the request.
        log.warn("event=rate_limit_exceeded route={} rule={}", rule.path(), limitKind);
        if (rule.refusalRedirect() != null) {
            response.sendRedirect(rule.refusalRedirect());
            return;
        }
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds));
        response.setContentType(MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
        ApiResponse<Void> body = ApiResponse.error(new ErrorResponse(
                "RATE_LIMITED",
                "요청이 너무 잦습니다. 잠시 후 다시 시도해 주세요."));
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }

    // --- package-private factories used by the config + tests --------------

    /**
     * Builds a filter backed purely by per-pod {@link IpRateLimiter}s (no
     * Redis). Used by unit tests that exercise filter/path-matching behavior
     * without needing a Redisson client, and equivalent to the former
     * per-pod-only behavior at replica=1.
     */
    static RateLimitFilter forRules(
            int loginLimit,
            int chatLimit,
            int confirmLimit,
            int refreshLimit,
            int mcpLimit,
            int mcpConcurrentPerIp,
            int mcpConcurrentGlobal,
            Duration mcpAsyncLeaseTimeout,
            Duration window,
            ObjectMapper objectMapper) {
        return forRules(loginLimit, chatLimit, confirmLimit, refreshLimit, mcpLimit, mcpConcurrentPerIp,
                mcpConcurrentPerIp, mcpConcurrentGlobal, mcpAsyncLeaseTimeout, window, objectMapper);
    }

    static RateLimitFilter forRules(
            int loginLimit,
            int chatLimit,
            int confirmLimit,
            int refreshLimit,
            int mcpLimit,
            int mcpConcurrentPerIp,
            int mcpStreamsPerIp,
            int mcpConcurrentGlobal,
            Duration mcpAsyncLeaseTimeout,
            Duration window,
            ObjectMapper objectMapper) {
        RequestConcurrencyLimiter mcpConcurrency =
                new RequestConcurrencyLimiter(mcpConcurrentPerIp, mcpConcurrentGlobal);
        RequestConcurrencyLimiter mcpStreams = new RequestConcurrencyLimiter(
                Math.min(mcpStreamsPerIp, mcpConcurrentGlobal), mcpConcurrentGlobal);
        return new RateLimitFilter(List.of(
                new Rule("/api/library/login", new IpRateLimiter(loginLimit, window)),
                new Rule("/api/chat", new IpRateLimiter(chatLimit, window)),
                new Rule("/api/library/reservations/confirm", new IpRateLimiter(confirmLimit, window)),
                new Rule("/api/auth/refresh", new IpRateLimiter(refreshLimit, window)),
                new Rule("/mcp", new IpRateLimiter(mcpLimit, window), mcpConcurrency, mcpStreams, true, null)),
                objectMapper, DEFAULT_TRUSTED_PROXY_COUNT, mcpAsyncLeaseTimeout);
    }

    /**
     * Builds the production filter: each rule is backed by a
     * {@link SharedIpRateLimiter} (Redis-shared across pods with a per-pod
     * fallback). {@code redissonClient} may
     * be {@code null} (feature disabled via {@link RateLimitProperties#isRedisEnabled()}
     * or no Redisson bean available) — {@link SharedIpRateLimiter} treats that
     * identically to a Redis outage and runs purely per-pod.
     */
    static RateLimitFilter forSharedRules(
            RateLimitProperties properties,
            RedissonClient redissonClient,
            RateLimitRedisMetrics redisMetrics,
            ObjectMapper objectMapper,
            String frontendOrigin) {
        Duration window = properties.getWindow();
        RequestConcurrencyLimiter mcpConcurrency = new RequestConcurrencyLimiter(
                properties.getMcpConcurrentPerIp(), properties.getMcpConcurrentGlobal());
        RequestConcurrencyLimiter mcpStreams = new RequestConcurrencyLimiter(
                Math.min(properties.getMcpStreamsPerIp(), properties.getMcpConcurrentGlobal()),
                properties.getMcpConcurrentGlobal());
        // Both password logins share one bucket per IP: the MCP library form takes the same
        // student id and password as the web library login.
        RateLimiterGate login =
                new SharedIpRateLimiter(redissonClient, "login", properties.getLoginPerMinute(), window, redisMetrics);
        // Both SmartID callbacks share one bucket per IP; each request is a sign-in at the school.
        RateLimiterGate ssoCallback = new SharedIpRateLimiter(
                redissonClient, "sso-callback", properties.getSsoCallbackPerMinute(), window, redisMetrics);
        // Per IP only: the seat registry owns the global stream cap (ssuai.library.seat-events.max-streams).
        RequestConcurrencyLimiter seatStreams =
                new RequestConcurrencyLimiter(properties.getSeatStreamsPerIp(), Integer.MAX_VALUE);
        String failedSignIn = frontendOrigin + "/auth/return?error=";
        return new RateLimitFilter(List.of(
                new Rule("/api/library/login", login),
                new Rule("/api/mcp/auth/library/callback", login),
                new Rule("/api/auth/saint/sso-callback", ssoCallback, null, null, true,
                        failedSignIn + "portal_unavailable"),
                new Rule("/api/auth/lms/sso-callback", ssoCallback, null, null, true,
                        failedSignIn + "lms_unknown"),
                new Rule("/api/library/seats/events", null, seatStreams, null, true, null),
                new Rule("/api/chat",
                        new SharedIpRateLimiter(redissonClient, "chat", properties.getChatPerMinute(), window, redisMetrics)),
                new Rule("/api/library/reservations/confirm",
                        new SharedIpRateLimiter(redissonClient, "confirm", properties.getConfirmPerMinute(), window, redisMetrics)),
                new Rule("/api/auth/refresh",
                        new SharedIpRateLimiter(redissonClient, "refresh", properties.getRefreshPerMinute(), window, redisMetrics)),
                new Rule("/mcp",
                        new SharedIpRateLimiter(redissonClient, "mcp", properties.getMcpPerMinute(), window, redisMetrics),
                        mcpConcurrency, mcpStreams, true, null)),
                objectMapper,
                properties.getTrustedProxyCount(),
                properties.getMcpAsyncLeaseTimeout());
    }
}
