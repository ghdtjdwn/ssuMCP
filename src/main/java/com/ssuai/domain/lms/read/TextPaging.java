package com.ssuai.domain.lms.read;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The paging contract shared by every LMS text tool (ADR 0103, 0105): an opaque
 * {@code {v:1,o:<offset>}} cursor, a {@code max_chars} range, and a slice that never exceeds the
 * JSON-escaped budget or splits a surrogate pair.
 */
public final class TextPaging {

    /** Serialized (JSON-escaped) text budget, leaving room for metadata under a 24,000-char response. */
    public static final int SERIALIZED_TEXT_BUDGET = 22_000;

    private TextPaging() {
    }

    /** Longest prefix whose JSON-escaped length fits the budget, never splitting a surrogate pair. */
    public static String fitSerialized(String text) {
        int serialized = 0;
        int end = 0;
        while (end < text.length()) {
            char c = text.charAt(end);
            int width = c == '"' || c == '\\' || c == '\n' || c == '\t' || c == '\r' || c == '\b' || c == '\f' ? 2
                    : c < 0x20 ? 6 : 1;
            if (serialized + width > SERIALIZED_TEXT_BUDGET) {
                break;
            }
            serialized += width;
            end++;
        }
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    public static int maxChars(Integer requested, LmsMaterialReadProperties properties) {
        if (requested == null) {
            return properties.getDefaultMaxChars();
        }
        if (requested < properties.getMinMaxChars() || requested > properties.getMaxMaxChars()) {
            throw new IllegalArgumentException("max_chars는 " + properties.getMinMaxChars() + "~"
                    + properties.getMaxMaxChars() + " 사이여야 해요. 받은 값: " + requested);
        }
        return requested;
    }

    public static String encodeCursor(long offset) {
        String json = "{\"v\":1,\"o\":" + offset + "}";
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    public static long decodeCursor(String cursor, ObjectMapper objectMapper) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            JsonNode node = objectMapper.readTree(Base64.getUrlDecoder().decode(cursor.strip()));
            if (node.path("v").asInt() == 1 && node.path("o").canConvertToLong() && node.path("o").isIntegralNumber()
                    && node.path("o").asLong() >= 0) {
                return node.path("o").asLong();
            }
        } catch (IllegalArgumentException | IOException malformed) {
            // fall through to the validation message
        }
        throw new IllegalArgumentException("cursor가 올바르지 않아요. 이전 응답의 nextCursor를 그대로 전달하거나 생략해 주세요.");
    }
}
