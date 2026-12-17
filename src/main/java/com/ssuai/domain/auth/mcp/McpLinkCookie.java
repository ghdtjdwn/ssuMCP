package com.ssuai.domain.auth.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Locale;

import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.AuthProperties;

/**
 * Proves at the SmartID callback that this browser pressed "continue" on our warning page for this
 * state. Without it, someone could build the SmartID URL with our callback and his own state himself
 * and have a student sign in, attaching the student's account to his MCP session.
 *
 * <p>The warning page's POST sets a cookie holding the state's SHA-256, scoped to that provider's
 * callback path; the callback refuses a state whose hash this browser does not hold. The cookie is
 * not cleared after use: a reload of the callback must still reach its earlier-outcome page.
 */
@Component
class McpLinkCookie {

    static final String SAINT = "ssuai_mcp_link_saint";
    static final String LMS = "ssuai_mcp_link_lms";

    private final AuthProperties authProperties;
    private final McpAuthProperties mcpAuthProperties;

    McpLinkCookie(AuthProperties authProperties, McpAuthProperties mcpAuthProperties) {
        this.authProperties = authProperties;
        this.mcpAuthProperties = mcpAuthProperties;
    }

    ResponseCookie issue(McpProviderType provider, String state) {
        return ResponseCookie.from(provider == McpProviderType.SAINT ? SAINT : LMS, hash(state))
                .httpOnly(true)
                // Lax still rides the SmartID return, a top-level GET navigation back to the callback.
                .sameSite("Lax")
                .secure(authProperties.getRefreshCookie().isSecure())
                .path("/api/mcp/auth/" + provider.name().toLowerCase(Locale.ROOT) + "/callback")
                .maxAge(mcpAuthProperties.getStateTtl())
                .build();
    }

    /** Null when {@code cookie} holds the hash of {@code state}; otherwise "absent" or "mismatch". */
    static String refusal(String cookie, String state) {
        if (cookie == null || cookie.isEmpty()) {
            return "absent";
        }
        if (state == null || !MessageDigest.isEqual(
                hash(state).getBytes(StandardCharsets.US_ASCII), cookie.getBytes(StandardCharsets.US_ASCII))) {
            return "mismatch";
        }
        return null;
    }

    static String hash(String state) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(state.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
