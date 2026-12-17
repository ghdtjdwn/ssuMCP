package com.ssuai.global.security;

import java.io.IOException;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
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
 * Refuses a new MCP transport session from an address that already holds its share of the pool.
 *
 * <p>The transport refuses every new session once its pool is full, and a session nobody closes
 * stays for the idle timeout. Without this, one address could open sessions until the pool was
 * full and keep everyone else (the chat agent included) out for that long.</p>
 */
class McpTransportSessionQuotaFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(McpTransportSessionQuotaFilter.class);
    private static final String SESSION_HEADER = "Mcp-Session-Id";

    private final McpTransportSessionLedger ledger;
    private final ObjectMapper objectMapper;
    private final int trustedProxyCount;

    McpTransportSessionQuotaFilter(
            McpTransportSessionLedger ledger, ObjectMapper objectMapper, int trustedProxyCount) {
        this.ledger = ledger;
        this.objectMapper = objectMapper;
        this.trustedProxyCount = trustedProxyCount;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"/mcp".equals(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String sessionId = request.getHeader(SESSION_HEADER);
        if (sessionId != null) {
            filterChain.doFilter(request, response);
            // Only what the transport accepted: a 404 for an expired id must not keep the ledger
            // entry alive, and a DELETE that failed or threw has not closed anything.
            if (response.getStatus() < 400) {
                if ("DELETE".equalsIgnoreCase(request.getMethod())) {
                    ledger.closed(sessionId);
                } else {
                    ledger.touched(sessionId);
                }
            }
            return;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientIp = ClientIpResolver.resolve(request, trustedProxyCount);
        if (!ledger.mayOpen(clientIp)) {
            // No client address in the log: it is the rate-limit convention here.
            log.warn("event=rate_limit_exceeded route=/mcp rule=sessions");
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader(HttpHeaders.RETRY_AFTER, "60");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE + ";charset=UTF-8");
            response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.error(new ErrorResponse(
                    "RATE_LIMITED",
                    "이 주소에서 열어 둔 MCP 연결이 너무 많습니다. 쓰지 않는 연결을 닫거나 잠시 후 다시 시도해 주세요."))));
            return;
        }
        try {
            filterChain.doFilter(request, response);
        } finally {
            String created = response.getHeader(SESSION_HEADER);
            if (created != null) {
                ledger.opened(created, clientIp);
            }
        }
    }
}
