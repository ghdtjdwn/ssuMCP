package com.ssuai.global.access;

import java.io.StringWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import com.ssuai.global.auth.AuthAttributes;
import com.ssuai.global.config.TraceIdFilter;
import com.ssuai.global.security.ClientIpResolver;

/**
 * Records access events: one per request, MCP tool call, login, session change and logout (ADR 0107,
 * schema in docs/security.md §4). Each event has two faces:
 * <ul>
 *   <li>a pseudonymous JSON line on the {@code ssuai.access} logger, which the collector ships off the
 *       server: user ref, never the student id or name;</li>
 *   <li>an identifiable row in the private {@code access_events} table ({@link AccessEventStore}).</li>
 * </ul>
 *
 * <p>The client IP is resolved to country, city and network operator here and then dropped; only the
 * /24 (IPv4) or /48 (IPv6) prefix is kept. Every field comes from a closed set or is length-bounded and
 * character-restricted, and the line is serialised by Jackson, so a hostile header cannot break the
 * line or add fields. Tool arguments and results, query strings, concrete paths and tokens are never
 * recorded. Recording never throws into the caller and never blocks it.
 */
@Component
public class AccessLog {

    /** Request attribute holding the MCP auth session id a tool call resolved. */
    public static final String MCP_SESSION_ATTRIBUTE = "ssuai.access.mcpSessionId";

    public enum Type { REQUEST, TOOL, LOGIN, SESSION, LOGOUT }

    public enum Channel { WEB, MCP }

    private static final Logger ACCESS = LoggerFactory.getLogger("ssuai.access");
    private static final Logger log = LoggerFactory.getLogger(AccessLog.class);
    private static final JsonFactory JSON = new JsonFactory();
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int ACTION_MAX = 96;
    private static final Pattern IPV4 = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final Pattern STATUS = Pattern.compile("[A-Z0-9_]{1,32}");
    /** A UUID or a 32-hex trace id; anything else a client sent becomes {@code none}. */
    private static final Pattern REQUEST_ID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}|[0-9a-fA-F]{32}");
    private static final Pattern PRODUCT = Pattern.compile("^([A-Za-z0-9._-]{1,40})(?:/(\\d{1,3})(?!\\d))?");
    /** Non-browser clients named on the shipped line; every other product token is {@code other}. */
    private static final Set<String> KNOWN_CLIENTS = Set.of(
            "python-httpx", "python-requests", "python-urllib", "aiohttp", "httpx", "node", "node-fetch", "undici",
            "axios", "curl", "wget", "okhttp", "go-http-client", "java", "apache-httpclient", "claude-user",
            "chatgpt-user", "openai-mcp", "cursor", "mcp-remote", "postmanruntime", "insomnia", "ssuagent");
    private static final Pattern ACTION_CHARS = Pattern.compile("[^A-Za-z0-9_ /{}.*:-]");
    private static final Pattern CLIENT_CHARS = Pattern.compile("[^a-z0-9._/-]+");
    private static final int CLIENT_MAX = 32;
    /** Client name per open MCP transport, so its disconnect names the same client. LRU-bounded. */
    private final Map<String, String> transportClients = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 4_096;
        }
    };
    private static final String[] PROXY_HEADERS = {"x-vercel-id", "x-vercel-forwarded-for", "x-vercel-proxy-signature"};

    private final AccessIdentity identity;
    private final AccessGeo geo;
    private final AccessEventStore store;
    private final int trustedProxyCount;
    private final Clock clock;

    public AccessLog(
            AccessIdentity identity,
            AccessGeo geo,
            AccessEventStore store,
            @Value("${ssuai.ratelimit.trusted-proxy-count:1}") int trustedProxyCount,
            Clock clock) {
        this.identity = identity;
        this.geo = geo;
        this.store = store;
        this.trustedProxyCount = trustedProxyCount;
        this.clock = clock;
    }

    /** One REST API request, written after the response status is known. */
    public void request(HttpServletRequest request, int httpStatus, long durationMs) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        // "/**" is the static-resource fallback, i.e. no API route matched (usually a 404).
        String action = request.getMethod() + " "
                + (pattern instanceof String route && !"/**".equals(route) ? route : "UNMATCHED");
        String outcome = httpStatus >= 500 ? "error" : httpStatus >= 400 ? "refused" : "ok";
        Channel channel = request.getRequestURI().startsWith("/api/mcp/") ? Channel.MCP : Channel.WEB;
        write(request, Type.REQUEST, channel, null, null, null, null, action, outcome, String.valueOf(httpStatus),
                durationMs);
        if (httpStatus < 400 && "POST /api/auth/logout".equals(action)) {
            write(request, Type.LOGOUT, Channel.WEB, null, null, null, null, "logout", "ok", "OK", 0);
        } else if (httpStatus < 400 && "DELETE /api/library/session".equals(action)) {
            write(request, Type.LOGOUT, Channel.WEB, null, null, null, "LIBRARY", "unlink", "ok", "OK", 0);
        }
    }

    /**
     * One MCP tool call; {@code status} comes from the tool metric (ADR 0104), {@code clientName} is the
     * MCP client's own {@code clientInfo.name}.
     */
    public void tool(String toolName, String clientName, String outcome, String status, long durationMs) {
        write(currentRequest(), Type.TOOL, Channel.MCP, null, null, mcpClient(clientName), null, toolName, outcome,
                status, durationMs);
    }

    /** A login result. {@code studentId} is the identity the provider confirmed, or null on failure. */
    public void login(String provider, Channel channel, boolean success, String studentId) {
        login(provider, channel, success, studentId, null);
    }

    /**
     * A login result with the profile the provider returned ({@code name}, {@code major}), which goes
     * only to the private table.
     */
    public void login(String provider, Channel channel, boolean success, String studentId, Profile profile) {
        write(currentRequest(), Type.LOGIN, channel, studentId, profile, null, provider, "login",
                success ? "ok" : "refused", success ? "OK" : "FAILED", 0);
    }

    /** Name and major as the school system returned them at login. */
    public record Profile(String name, String major) {
    }

    /** MCP auth session lifecycle: {@code create}. */
    public void session(String action, String mcpSessionId) {
        HttpServletRequest request = currentRequest();
        if (request != null && mcpSessionId != null) {
            request.setAttribute(MCP_SESSION_ATTRIBUTE, mcpSessionId);
        }
        write(request, Type.SESSION, Channel.MCP, null, null, null, null, action, "ok", "OK", 0);
    }

    /**
     * MCP transport lifecycle from {@link AccessLogFilter}, which runs outside the request scope and so
     * passes the request itself: {@code connect} for a transport the response just created (its id is
     * not on the request yet; {@code clientName} from the initialize request), {@code disconnect} for
     * the transport on the request, named by the client it connected as.
     */
    void mcpTransport(HttpServletRequest request, String action, String transportId, String clientName) {
        String client;
        synchronized (transportClients) {
            if ("connect".equals(action)) {
                request.setAttribute(TRANSPORT_ATTRIBUTE, transportId);
                client = mcpClient(clientName);
                transportClients.put(transportId, client);
            } else {
                client = transportClients.remove(transportId);
            }
        }
        write(request, Type.SESSION, Channel.MCP, null, null, client == null ? "unknown" : client, null, action,
                "ok", "OK", 0);
    }

    /**
     * The MCP client as it names itself ({@code clientInfo.name}), lower-cased, limited to
     * {@code [a-z0-9._/-]} and the 32-character column; {@code unknown} when it sent none. Only for the
     * access event: the metric tag stays the closed bucket of {@code McpToolCallMetrics.client}.
     */
    static String mcpClient(String name) {
        if (name == null) {
            return "unknown";
        }
        String cleaned = CLIENT_CHARS.matcher(name.strip().toLowerCase(Locale.ROOT)).replaceAll("_");
        cleaned = cleaned.length() > CLIENT_MAX ? cleaned.substring(0, CLIENT_MAX) : cleaned;
        return cleaned.isEmpty() ? "unknown" : cleaned;
    }

    /** Logout or provider unlink; {@code provider} null for all providers. */
    public void logout(String action, String provider, Channel channel, String status) {
        HttpServletRequest request = currentRequest();
        write(request, Type.LOGOUT, channel, null, null, null, provider, action,
                "OK".equals(status) ? "ok" : "refused", status, 0);
        if (request != null && channel == Channel.MCP) {
            // The logout itself is still attributed; calls after it are looked up again.
            identity.evictMcpSession(mcpSession(request));
        }
    }

    private void write(HttpServletRequest request, Type type, Channel channel, String studentId, Profile profile,
            String client, String provider, String action, String outcome, String status, long durationMs) {
        try {
            InetAddress address = request == null ? null
                    : address(ClientIpResolver.resolve(request, trustedProxyCount));
            String ua = request == null ? "none" : uaSummary(request.getHeader("User-Agent"));
            String student = studentId != null ? studentId : student(request);
            if (!AccessEvent.isStudentId(student)) {
                student = null;
            }
            AccessEvent event = new AccessEvent(
                    Instant.now(clock).truncatedTo(ChronoUnit.MILLIS),
                    "ssumcp",
                    type.name().toLowerCase(Locale.ROOT),
                    channel.name().toLowerCase(Locale.ROOT),
                    student,
                    profile == null ? null : bound(profile.name(), 64),
                    profile == null ? null : bound(profile.major(), 128),
                    student == null ? AccessIdentity.ANON : identity.userRef(student),
                    sessionRef(request, address, ua),
                    client != null ? client : webClient(request),
                    provider == null ? "none" : provider.toLowerCase(Locale.ROOT),
                    action(action),
                    outcome,
                    status != null && STATUS.matcher(status).matches() ? status : "OTHER",
                    (int) Math.min(Integer.MAX_VALUE, Math.max(0, durationMs)),
                    ipPrefix(address),
                    address == null || isPrivate(address) ? AccessGeo.Geo.NONE : geo.lookup(address),
                    via(request, address, ua),
                    ua,
                    requestId(request));
            ACCESS.info(line(event));
            store.offer(event);
        } catch (Throwable throwable) {
            log.debug("access event dropped: {}", throwable.getClass().getSimpleName());
        }
    }

    /** The shipped line: pseudonymous, no student id, name, major or raw IP. Field order is the contract. */
    static String line(AccessEvent event) throws java.io.IOException {
        StringWriter out = new StringWriter(512);
        try (JsonGenerator json = JSON.createGenerator(out)) {
            json.writeStartObject();
            json.writeStringField("kind", "access");
            json.writeNumberField("v", 1);
            json.writeStringField("ts", event.ts().toString());
            json.writeStringField("service", event.service());
            json.writeStringField("type", event.type());
            json.writeStringField("channel", event.channel());
            json.writeStringField("user", event.userRef());
            json.writeStringField("session", event.session());
            json.writeStringField("client", event.client());
            json.writeStringField("provider", event.provider());
            json.writeStringField("action", event.action());
            json.writeStringField("outcome", event.outcome());
            json.writeStringField("status", event.status());
            json.writeNumberField("duration_ms", event.durationMs());
            json.writeStringField("ip_prefix", event.ipPrefix());
            json.writeStringField("geo_country", event.geo().country());
            json.writeStringField("geo_city", event.geo().city());
            writeCoordinate(json, "geo_lat", event.geo().lat());
            writeCoordinate(json, "geo_lon", event.geo().lon());
            json.writeStringField("net_org", event.geo().org());
            json.writeStringField("via", event.via());
            json.writeStringField("ua", event.ua());
            json.writeStringField("rid", event.rid());
            json.writeEndObject();
        }
        return out.toString();
    }

    private static void writeCoordinate(JsonGenerator json, String field, Double value) throws java.io.IOException {
        if (value == null) {
            json.writeNullField(field);
        } else {
            json.writeNumberField(field, value);
        }
    }

    private static String bound(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String stripped = value.strip();
        return stripped.length() > max ? stripped.substring(0, max) : stripped;
    }

    /** Student id of the caller: the web JWT, else the MCP session's signed-in student. */
    private String student(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        if (request.getAttribute(AuthAttributes.STUDENT_ID) instanceof String webStudent) {
            return webStudent;
        }
        String mcpSession = mcpSession(request);
        String transport = transport(request);
        return mcpSession != null || transport != null ? identity.mcpStudentId(mcpSession, transport) : null;
    }

    private String sessionRef(HttpServletRequest request, InetAddress address, String ua) {
        if (request == null) {
            return AccessIdentity.NO_SESSION;
        }
        String mcpSession = mcpSession(request);
        if (mcpSession != null) {
            return identity.sessionRef("mcp:" + mcpSession);
        }
        String transport = transport(request);
        if (transport != null) {
            return identity.sessionRef("mcp-transport:" + transport);
        }
        LocalDate today = LocalDate.now(clock.withZone(KST));
        if (request.getAttribute(AuthAttributes.STUDENT_ID) instanceof String webStudent) {
            return identity.sessionRef("web:" + webStudent + ":" + today);
        }
        // The /24 (/48) prefix, never the full address: the prefix and ua are on the same line, so a
        // full address here could be recovered by trying 256 values with the key (ADR 0107).
        return identity.sessionRef("web-anon:" + ipPrefix(address) + ":" + ua + ":" + today);
    }

    private static String mcpSession(HttpServletRequest request) {
        return request.getAttribute(MCP_SESSION_ATTRIBUTE) instanceof String id && !id.isBlank() ? id : null;
    }

    private static String transport(HttpServletRequest request) {
        String id = request.getAttribute(TRANSPORT_ATTRIBUTE) instanceof String created
                ? created : request.getHeader("Mcp-Session-Id");
        return id == null || id.isBlank() ? null : id.strip();
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        return attributes instanceof ServletRequestAttributes servlet ? servlet.getRequest() : null;
    }

    static String action(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String cleaned = ACTION_CHARS.matcher(value).replaceAll("_");
        return cleaned.length() > ACTION_MAX ? cleaned.substring(0, ACTION_MAX) : cleaned;
    }

    /** The client address, or null for anything that is not an IP literal. Never resolves a host name. */
    static InetAddress address(String candidate) {
        if (candidate == null) {
            return null;
        }
        String value = candidate.strip();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        Matcher v4 = IPV4.matcher(value);
        if (v4.matches()) {
            for (int i = 1; i <= 4; i++) {
                if (Integer.parseInt(v4.group(i)) > 255) {
                    return null;
                }
            }
        } else if (value.indexOf(':') < 0 || !IPV6.matcher(value).matches()) {
            return null;
        }
        try {
            // Only digits, hex, ':' and '.' can reach here, so this parses a literal and never resolves a name.
            return InetAddress.getByName(value);
        } catch (Exception exception) {
            return null;
        }
    }

    /** {@code a.b.c.0/24} for IPv4, the /48 for IPv6, else {@code none}. */
    static String ipPrefix(InetAddress address) {
        if (address == null) {
            return "none";
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            return (bytes[0] & 0xff) + "." + (bytes[1] & 0xff) + "." + (bytes[2] & 0xff) + ".0/24";
        }
        return String.format("%x:%x:%x::/48", ((bytes[0] & 0xff) << 8) | (bytes[1] & 0xff),
                ((bytes[2] & 0xff) << 8) | (bytes[3] & 0xff), ((bytes[4] & 0xff) << 8) | (bytes[5] & 0xff));
    }

    private static String via(HttpServletRequest request, InetAddress address, String ua) {
        if (request == null) {
            return "internal";
        }
        String forwarded = request.getHeader(ClientIpResolver.X_FORWARDED_FOR);
        if ((forwarded == null || forwarded.isBlank()) && (address == null || isPrivate(address))) {
            return "internal";
        }
        for (String header : PROXY_HEADERS) {
            if (request.getHeader(header) != null) {
                return "proxy";
            }
        }
        return isBrowser(ua) ? "direct" : "server";
    }

    private static boolean isPrivate(InetAddress address) {
        return address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress()
                || address.isAnyLocalAddress()
                || (address.getAddress().length == 16 && (address.getAddress()[0] & 0xfe) == 0xfc);
    }

    private static String webClient(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String ua = request.getHeader("User-Agent");
        if (ua == null || ua.isBlank()) {
            return "unknown";
        }
        return isBrowser(uaSummary(ua)) ? "browser" : "other";
    }

    private static boolean isBrowser(String summary) {
        return summary.startsWith("chrome ") || summary.startsWith("safari ") || summary.startsWith("firefox ")
                || summary.startsWith("edge ") || summary.startsWith("samsung ") || summary.startsWith("whale ")
                || summary.startsWith("browser ");
    }

    /** {@code <family> <major> <os>} for browsers, else the first product token; never the raw string. */
    static String uaSummary(String raw) {
        if (raw == null || raw.isBlank()) {
            return "none";
        }
        String ua = raw.length() > 512 ? raw.substring(0, 512) : raw;
        if (ua.startsWith("Mozilla/")) {
            String family;
            String token;
            if (ua.contains("Edg/")) {
                family = "edge";
                token = "Edg/";
            } else if (ua.contains("SamsungBrowser/")) {
                family = "samsung";
                token = "SamsungBrowser/";
            } else if (ua.contains("Whale/")) {
                family = "whale";
                token = "Whale/";
            } else if (ua.contains("Firefox/")) {
                family = "firefox";
                token = "Firefox/";
            } else if (ua.contains("Chrome/") || ua.contains("CriOS/")) {
                family = "chrome";
                token = ua.contains("Chrome/") ? "Chrome/" : "CriOS/";
            } else if (ua.contains("Safari/") && ua.contains("Version/")) {
                family = "safari";
                token = "Version/";
            } else {
                family = "browser";
                token = null;
            }
            String major = token == null ? "0" : major(ua, token);
            return family + " " + major + " " + os(ua);
        }
        // Only a known client name and a 1-3 digit major version: a self-chosen token cannot carry data.
        Matcher product = PRODUCT.matcher(ua.strip());
        if (!product.find() || !KNOWN_CLIENTS.contains(product.group(1).toLowerCase(Locale.ROOT))) {
            return "other";
        }
        String name = product.group(1).toLowerCase(Locale.ROOT);
        return product.group(2) == null ? name : name + "/" + product.group(2);
    }

    private static String major(String ua, String token) {
        int start = ua.indexOf(token) + token.length();
        int end = start;
        while (end < ua.length() && end - start < 4 && Character.isDigit(ua.charAt(end))) {
            end++;
        }
        return end > start ? ua.substring(start, end) : "0";
    }

    private static String os(String ua) {
        if (ua.contains("iPhone") || ua.contains("iPad")) {
            return "ios";
        }
        if (ua.contains("Android")) {
            return "android";
        }
        if (ua.contains("Windows")) {
            return "windows";
        }
        if (ua.contains("Mac OS X") || ua.contains("Macintosh")) {
            return "macos";
        }
        if (ua.contains("Linux")) {
            return "linux";
        }
        return "other";
    }

    private static String requestId(HttpServletRequest request) {
        if (request == null) {
            return "none";
        }
        // TraceIdFilter's id: in its MDC during the request, on the response header afterwards.
        String value = MDC.get(TraceIdFilter.TRACE_ID_KEY);
        if (value == null && request.getAttribute(REQUEST_ID_ATTRIBUTE) instanceof String id) {
            value = id;
        }
        return value != null && REQUEST_ID.matcher(value).matches() ? value : "none";
    }

    /** Set by {@link AccessLogFilter} from the response's {@code X-Trace-Id}. */
    static final String REQUEST_ID_ATTRIBUTE = "ssuai.access.requestId";
    private static final String TRANSPORT_ATTRIBUTE = "ssuai.access.transportId";
}
