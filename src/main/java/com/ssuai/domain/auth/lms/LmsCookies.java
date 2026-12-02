package com.ssuai.domain.auth.lms;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Raw {@code Cookie} header value captured after the LMS two-phase auth
 * (SmartID SSO → gw-cb.php → canvas dashboard). Sent as-is on every
 * canvas.ssu.ac.kr API request. Never logged — see docs/security.md §4.
 */
public record LmsCookies(
        String rawCookieHeader,
        String sessionKey,
        long credentialVersion,
        String cookieJarPayload) {

    private static final String BEARER_COOKIE = "xn_api_token";
    private static final ObjectMapper JSON = new ObjectMapper();

    public LmsCookies(String rawCookieHeader) {
        this(rawCookieHeader, null, 0L, null);
    }

    public LmsCookies(String rawCookieHeader, String sessionKey, long credentialVersion) {
        this(rawCookieHeader, sessionKey, credentialVersion, null);
    }

    public LmsCookies {
        if ((rawCookieHeader == null || rawCookieHeader.isBlank())
                && (cookieJarPayload == null || cookieJarPayload.isBlank())) {
            throw new IllegalArgumentException("rawCookieHeader or cookieJarPayload is required");
        }
        if (credentialVersion < 0) {
            throw new IllegalArgumentException("credentialVersion must not be negative");
        }
    }

    /**
     * True when the LearningX bearer this login depends on can no longer work: its JWT {@code exp}
     * has passed, or a stored session (cookie jar) has no live one for {@code apiHost}. With two
     * cookies of that name the one the jar would send to {@code apiHost} decides. A plain header
     * without the cookie is left to the upstream, as before.
     */
    public boolean bearerExpired(URI apiHost, Instant now) {
        String token;
        if (cookieJarPayload != null && !cookieJarPayload.isBlank()) {
            token = LmsCookieJar.fromSerialized(cookieJarPayload).valueFor(apiHost, BEARER_COOKIE);
            if (token == null) {
                return true;
            }
        } else {
            token = headerValue(BEARER_COOKIE);
            if (token == null) {
                return false;
            }
        }
        return token.isBlank() || isExpiredJwt(token, now);
    }

    /** Whether this login established a Canvas session that is still within its lifetime (ADR 0106). */
    public boolean canvasSessionEstablished(Instant now) {
        return cookieJarPayload != null && !cookieJarPayload.isBlank()
                && LmsCookieJar.fromSerialized(cookieJarPayload).canvasSessionEstablished(now);
    }

    /** Never prints cookie values: they are session credentials. */
    @Override
    public String toString() {
        return "LmsCookies[sessionKey=" + (sessionKey == null ? null : LmsSessionStore.fingerprint(sessionKey))
                + ", credentialVersion=" + credentialVersion + ", values=<redacted>]";
    }

    /** Whether a live cookie of this name would be sent to {@code host}. */
    public boolean has(URI host, String name) {
        if (cookieJarPayload != null && !cookieJarPayload.isBlank()) {
            return LmsCookieJar.fromSerialized(cookieJarPayload).valueFor(host, name) != null;
        }
        return headerValue(name) != null;
    }

    private String headerValue(String name) {
        for (String pair : rawCookieHeader.split(";")) {
            String[] nameValue = pair.strip().split("=", 2);
            if (nameValue.length == 2 && name.equals(nameValue[0])) {
                return nameValue[1];
            }
        }
        return null;
    }

    /** True only for a JWT whose {@code exp} has passed; anything unreadable is left to the upstream. */
    public static boolean isExpiredJwt(String token, Instant now) {
        return jwtExpiry(token).map(exp -> exp.isBefore(now)).orElse(false);
    }

    /** The {@code exp} of a JWT, if the value is one. */
    public static java.util.Optional<Instant> jwtExpiry(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return java.util.Optional.empty();
        }
        try {
            JsonNode exp = JSON.readTree(Base64.getUrlDecoder().decode(parts[1])).path("exp");
            return exp.isNumber() ? java.util.Optional.of(Instant.ofEpochSecond(exp.asLong()))
                    : java.util.Optional.empty();
        } catch (IOException | IllegalArgumentException unreadable) {
            return java.util.Optional.empty();
        }
    }
}
