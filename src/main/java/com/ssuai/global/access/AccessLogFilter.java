package com.ssuai.global.access;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Writes a {@code request} access event for every {@code /api/**} request, and {@code connect} /
 * {@code disconnect} session events for the MCP transport. Tool calls on {@code /mcp} are written
 * by the tool wrapper instead, and the actuator (health, metrics scrape) is never logged.
 *
 * <p>Registered by {@link AccessLogFilterConfig} outside the JWT and trace filters, so it sees the
 * final status, the authenticated student (request attribute) and the trace id (response header).
 */
class AccessLogFilter extends OncePerRequestFilter {

    private static final int INITIALIZE_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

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
        // An initialize (POST /mcp without a transport id) carries clientInfo.name: keep its first bytes.
        if ("POST".equals(request.getMethod()) && request.getRequestURI().equals("/mcp")
                && request.getHeader("Mcp-Session-Id") == null) {
            request = new ContentCachingRequestWrapper(request, INITIALIZE_BYTES);
        }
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
            accessLog.mcpTransport(request, "connect", response.getHeader("Mcp-Session-Id"), clientName(request));
        } else if ("DELETE".equals(request.getMethod()) && request.getHeader("Mcp-Session-Id") != null) {
            accessLog.mcpTransport(request, "disconnect", request.getHeader("Mcp-Session-Id"), null);
        }
    }

    /** {@code params.clientInfo.name} of the initialize request, or null. */
    private static String clientName(HttpServletRequest request) {
        if (!(request instanceof ContentCachingRequestWrapper cached)) {
            return null;
        }
        try {
            JsonNode name = JSON.readTree(cached.getContentAsByteArray()).path("params").path("clientInfo").path("name");
            return name.isTextual() ? name.asText() : null;
        } catch (IOException | RuntimeException notJson) {
            return null;
        }
    }
}
