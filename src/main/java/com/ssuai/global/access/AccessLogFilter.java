package com.ssuai.global.access;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Writes a {@code request} access event for every {@code /api/**} request, and {@code connect} /
 * {@code disconnect} session events for the MCP transport. Tool calls on {@code /mcp} are written
 * by the tool wrapper instead, and the actuator (health, metrics scrape) is never logged.
 *
 * <p>Registered by {@link AccessLogFilterConfig} outside the JWT and trace filters, so it sees the
 * final status, the authenticated student (request attribute) and the trace id (response header).
 */
class AccessLogFilter extends OncePerRequestFilter {

    private final AccessLog accessLog;

    AccessLogFilter(AccessLog accessLog) {
        this.accessLog = accessLog;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !(path.startsWith("/api/") || path.equals("/mcp"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        int status = 500;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            try {
                String traceId = response.getHeader("X-Trace-Id");
                if (traceId != null) {
                    request.setAttribute(AccessLog.REQUEST_ID_ATTRIBUTE, traceId);
                }
                if (request.getRequestURI().equals("/mcp")) {
                    mcpLifecycle(request, response);
                } else {
                    accessLog.request(request, status, (System.nanoTime() - start) / 1_000_000L);
                }
            } catch (RuntimeException ignored) {
                // Logging never fails a request.
            }
        }
    }

    private void mcpLifecycle(HttpServletRequest request, HttpServletResponse response) {
        boolean newTransport = request.getHeader("Mcp-Session-Id") == null
                && response.getHeader("Mcp-Session-Id") != null;
        if ("POST".equals(request.getMethod()) && newTransport) {
            accessLog.session("connect", null, response.getHeader("Mcp-Session-Id"));
        } else if ("DELETE".equals(request.getMethod()) && request.getHeader("Mcp-Session-Id") != null) {
            accessLog.session("disconnect", null);
        }
    }
}
