package com.ssuai.domain.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.regex.Pattern;

/**
 * Binds a web u-SAINT login to the browser that started it (ADR 0112).
 *
 * <p>The browser keeps a random nonce and sends only its SHA-256 as {@code state}. The state
 * rides through SmartID to the callback and is stored with the one-time exchange code; the
 * exchange hands out a session only to a request that presents the nonce. A callback link that
 * carries someone else's finished SmartID login therefore cannot sign another browser in.
 */
public final class WebLoginState {

    /** base64url of a SHA-256 digest, no padding. */
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

    /** The callback's parameters after {@link #untangle}. */
    public record Return(String state, String sToken, String sIdno) {
    }

    private WebLoginState() {
    }

    public static boolean wellFormed(String state) {
        return state != null && FORMAT.matcher(state).matches();
    }

    public static boolean matches(String state, String nonce) {
        if (state == null || nonce == null || nonce.isEmpty() || nonce.length() > 200) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.UTF_8));
            String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.US_ASCII), state.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * SmartID appends {@code ?sToken=...&sIdno=...} to our return URL even though it already has
     * {@code ?state=...}, so {@code state} arrives as {@code <state>?sToken=<token>} and
     * {@code sToken} is missing. The MCP callbacks see the same shape (McpSaintAuthController).
     */
    public static Return untangle(String state, String sToken, String sIdno) {
        if (state == null || !state.contains("?")) {
            return new Return(state, sToken, sIdno);
        }
        int q = state.indexOf('?');
        for (String pair : state.substring(q + 1).split("&")) {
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
        return new Return(state.substring(0, q), sToken, sIdno);
    }
}
