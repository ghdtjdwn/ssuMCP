package com.ssuai.global.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Tunable per-IP rate-limit settings ({@code ssuai.ratelimit.*}) for the
 * abuse-prone endpoints guarded by {@link RateLimitFilter}.
 *
 * <p>Defaults are deliberately <em>generous</em> — they exist to stop abuse
 * (brute-force, LLM-cost exhaustion), not to throttle a normal user clicking
 * around. Per-IP, per-minute by default. Override per environment via config.</p>
 */
@Component
@ConfigurationProperties(prefix = "ssuai.ratelimit")
public class RateLimitProperties {

    /** The rolling window each limit is counted over. */
    private Duration window = Duration.ofMinutes(1);

    /** Max {@code POST /api/library/login} requests per IP per window. */
    private int loginPerMinute = 10;

    /**
     * Max {@code GET /api/auth/saint/sso-callback} and {@code /api/auth/lms/sso-callback} requests
     * per IP per window, both together. Each one is a sign-in at the school, and anyone can send
     * made-up tokens. A student signs in once, but many students share one campus NAT address and
     * a refusal throws away their one-time SmartID token, so this is set well above the 10 of the
     * password login. The school burst as a whole is bounded by the sign-in gate, not this.
     */
    private int ssoCallbackPerMinute = 60;

    /**
     * Max open {@code GET /api/library/seats/events} streams from one IP. Browsers connect
     * directly, one stream per floor per visible tab, so a campus NAT address carries many
     * students: this is half of the 2,000-stream global cap. A refused stream only loses live
     * updates; the page retries later and still refreshes seats on its own timer.
     */
    private int seatStreamsPerIp = 1000;

    /**
     * Max live MCP transport sessions one IP may hold; 0 turns the cap off. The transport pool is
     * 20,000 and an unclosed session stays for the idle timeout (24 h), so without a share per
     * address one address could fill the pool and lock every other client out. A quarter of the
     * pool: all clients together opened under 1,000 sessions in the week before launch, and the
     * chat agent and the big AI tools each arrive from few addresses.
     */
    private int mcpSessionsPerIp = 5000;

    /** Max {@code POST /api/chat} requests per IP per window. */
    private int chatPerMinute = 30;

    /**
     * Max {@code POST /api/library/reservations/confirm} requests per IP per
     * window. This executes real seat reserve/cancel/swap on oasis.ssu.ac.kr, so
     * it is the write-abuse target; kept moderate (a normal user confirms a
     * handful of times, never dozens per minute).
     */
    private int confirmPerMinute = 20;

    /**
     * Max {@code POST /api/auth/refresh} requests per IP per window. Generous —
     * a legitimate open tab refreshes its access token periodically; this only
     * stops a refresh flood.
     */
    private int refreshPerMinute = 60;

    /**
     * Max Streamable HTTP MCP requests per IP per window. One IP can be a gateway (PlayMCP, the
     * Claude.ai connector) carrying many students.
     */
    private int mcpPerMinute = 600;

    /**
     * Max concurrent MCP requests from one resolved client IP on a single pod, listening GET streams
     * included. A gateway or a client with parallel tool calls fits; ten sources are needed to fill
     * the global cap.
     */
    private int mcpConcurrentPerIp = 16;

    /**
     * Max listening GET streams from one resolved client IP on a single pod. A stream holds its lease
     * up to {@link #mcpAsyncLeaseTimeout}, so a client reopening transports cannot pile them up.
     */
    private int mcpStreamsPerIp = 4;

    /**
     * Max concurrent MCP requests across all clients on a single pod. Below the 200 Tomcat threads, so
     * REST and login callbacks keep room even when every MCP lease is a synchronous tool call.
     */
    private int mcpConcurrentGlobal = 160;

    /**
     * Hard lifetime for an async MCP SSE request while it owns a concurrency
     * lease. The WebMVC MCP SDK creates these streams with an infinite servlet
     * timeout, so a disconnected idle client can otherwise keep a slot until
     * the pod restarts. Streamable HTTP clients may reconnect a listening GET;
     * request-response streams already have a much shorter MCP request timeout.
     */
    private Duration mcpAsyncLeaseTimeout = Duration.ofMinutes(5);

    /**
     * Whether the inbound per-IP limiter shares its counters via Redis.
     * Defaults on: at replica=1 this is
     * behaviorally identical to the old per-pod-only counter, and it removes
     * the "limit × replicas" leak the moment replicas &gt; 1 — no config
     * change needed to get correct multi-pod behavior. A Redis outage or a
     * missing Redisson bean falls back to the exact same per-pod counting
     * this flag would otherwise disable (see {@link SharedIpRateLimiter}).
     */
    private boolean redisEnabled = true;

    /**
     * Number of trusted reverse-proxy hops between the client and this
     * service that append to {@code X-Forwarded-For}
     * ({@link ClientIpResolver}). Default {@code 1} covers the standard k3s
     * Traefik ingress deployment with no config change. Routes additionally
     * fronted by a Vercel proxy need {@code 2}. {@code 0} disables XFF
     * trust entirely (always uses {@code getRemoteAddr()}).
     */
    private int trustedProxyCount = 1;

    public Duration getWindow() {
        return window;
    }

    public void setWindow(Duration window) {
        this.window = window;
    }

    public int getLoginPerMinute() {
        return loginPerMinute;
    }

    public void setLoginPerMinute(int loginPerMinute) {
        this.loginPerMinute = loginPerMinute;
    }

    public int getSsoCallbackPerMinute() {
        return ssoCallbackPerMinute;
    }

    public void setSsoCallbackPerMinute(int ssoCallbackPerMinute) {
        this.ssoCallbackPerMinute = ssoCallbackPerMinute;
    }

    public int getSeatStreamsPerIp() {
        return seatStreamsPerIp;
    }

    public void setSeatStreamsPerIp(int seatStreamsPerIp) {
        this.seatStreamsPerIp = seatStreamsPerIp;
    }

    public int getMcpSessionsPerIp() {
        return mcpSessionsPerIp;
    }

    public void setMcpSessionsPerIp(int mcpSessionsPerIp) {
        this.mcpSessionsPerIp = mcpSessionsPerIp;
    }

    public int getChatPerMinute() {
        return chatPerMinute;
    }

    public void setChatPerMinute(int chatPerMinute) {
        this.chatPerMinute = chatPerMinute;
    }

    public int getConfirmPerMinute() {
        return confirmPerMinute;
    }

    public void setConfirmPerMinute(int confirmPerMinute) {
        this.confirmPerMinute = confirmPerMinute;
    }

    public int getRefreshPerMinute() {
        return refreshPerMinute;
    }

    public void setRefreshPerMinute(int refreshPerMinute) {
        this.refreshPerMinute = refreshPerMinute;
    }

    public int getMcpPerMinute() {
        return mcpPerMinute;
    }

    public void setMcpPerMinute(int mcpPerMinute) {
        this.mcpPerMinute = mcpPerMinute;
    }

    public int getMcpConcurrentPerIp() {
        return mcpConcurrentPerIp;
    }

    public void setMcpConcurrentPerIp(int mcpConcurrentPerIp) {
        this.mcpConcurrentPerIp = mcpConcurrentPerIp;
    }

    public int getMcpStreamsPerIp() {
        return mcpStreamsPerIp;
    }

    public void setMcpStreamsPerIp(int mcpStreamsPerIp) {
        this.mcpStreamsPerIp = mcpStreamsPerIp;
    }

    public int getMcpConcurrentGlobal() {
        return mcpConcurrentGlobal;
    }

    public void setMcpConcurrentGlobal(int mcpConcurrentGlobal) {
        this.mcpConcurrentGlobal = mcpConcurrentGlobal;
    }

    public Duration getMcpAsyncLeaseTimeout() {
        return mcpAsyncLeaseTimeout;
    }

    public void setMcpAsyncLeaseTimeout(Duration mcpAsyncLeaseTimeout) {
        if (mcpAsyncLeaseTimeout == null || mcpAsyncLeaseTimeout.isZero()
                || mcpAsyncLeaseTimeout.isNegative() || mcpAsyncLeaseTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("mcpAsyncLeaseTimeout must be at least 1ms");
        }
        this.mcpAsyncLeaseTimeout = mcpAsyncLeaseTimeout;
    }

    public boolean isRedisEnabled() {
        return redisEnabled;
    }

    public void setRedisEnabled(boolean redisEnabled) {
        this.redisEnabled = redisEnabled;
    }

    public int getTrustedProxyCount() {
        return trustedProxyCount;
    }

    public void setTrustedProxyCount(int trustedProxyCount) {
        if (trustedProxyCount < 0) {
            throw new IllegalArgumentException("trustedProxyCount must be >= 0");
        }
        this.trustedProxyCount = trustedProxyCount;
    }
}
