package com.ssuai.global.observability;

import java.util.regex.Pattern;

/**
 * Makes an exception or error text safe for one log line: first line only, credential-looking
 * parts redacted, length-bounded. For texts we do not control (native/library messages), so a
 * cookie, token or signed URL that slips into one never reaches the shipped logs.
 */
public final class LogText {

    private static final Pattern QUERY = Pattern.compile("\\?\\S*");
    private static final Pattern SECRET_PAIR = Pattern.compile(
            "(?i)\\b([\\w-]*(?:cookie|token|session|sso|auth|passw(?:or)?d|secret|key)[\\w-]*)\\s*[=:]\\s*[^\\s,;&]+");
    // Opaque runs this long are tokens or cookie values, not words a parser error uses.
    private static final Pattern OPAQUE = Pattern.compile("[A-Za-z0-9+/_%=.-]{32,}");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    private LogText() {
    }

    public static String oneLine(String text, int max) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String line = text.strip().lines().findFirst().orElse("");
        line = QUERY.matcher(line).replaceAll("?<redacted>");
        line = SECRET_PAIR.matcher(line).replaceAll("$1=<redacted>");
        line = OPAQUE.matcher(line).replaceAll("<redacted>");
        line = CONTROL.matcher(line).replaceAll(" ");
        return line.length() > max ? line.substring(0, max) : line;
    }
}
