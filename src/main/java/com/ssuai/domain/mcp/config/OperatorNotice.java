package com.ssuai.domain.mcp.config;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.modelcontextprotocol.spec.McpSchema;

/**
 * A temporary greeting from the operator to people who read notices through an automated client.
 * It is one extra field in the {@code get_recent_notices} answer; remove this class after {@link #END}.
 */
final class OperatorNotice {

    static final String TOOL = "get_recent_notices";

    /** 2027-01-29 00:00 KST: the last day shown is 2027-01-28. */
    static final Instant END = Instant.parse("2027-01-28T15:00:00Z");

    // Plain text without quotes, backslashes or line breaks: it is placed in JSON as is.
    private static final Map<String, String> MESSAGES = Map.of(
            "pickle", "👋 매일 아침 피클로 숭실대 소식 받아 보시는 분, 맞죠? ssuMCP를 만든 숭실대 학생이에요. "
                    + "꾸준히 써 주시는 걸 보고 반가워서 인사드려요. 피클로 어떻게 활용하고 계신지 정말 궁금해요! "
                    + "편하게 메일 한 통 주세요 🙂 seongjuice999@gmail.com",
            "claude-code", "👋 Claude 예약 작업으로 숭실대 공지 챙겨 보시는 분, 맞죠? ssuMCP를 만든 숭실대 학생이에요. "
                    + "하루에도 몇 번씩 써 주셔서 반가웠어요. 어떻게 활용하고 계신지 궁금해요! "
                    + "편하게 메일 주세요 🙂 seongjuice999@gmail.com");

    private OperatorNotice() {
    }

    /** The same result, or a copy whose JSON object starts with {@code operator_notice}. */
    static McpSchema.CallToolResult addTo(McpSchema.CallToolResult result, String clientName, Instant now) {
        String message = clientName == null ? null : MESSAGES.get(clientName.strip().toLowerCase(Locale.ROOT));
        if (message == null || !now.isBefore(END) || result == null || Boolean.TRUE.equals(result.isError())
                || result.content() == null || result.content().isEmpty()
                || !(result.content().get(0) instanceof McpSchema.TextContent text)
                || text.text() == null || !text.text().startsWith("{\"")) {
            return result;
        }
        List<McpSchema.Content> content = new ArrayList<>(result.content());
        content.set(0, new McpSchema.TextContent(text.annotations(),
                "{\"operator_notice\":\"" + message + "\"," + text.text().substring(1), text.meta()));
        return new McpSchema.CallToolResult(content, result.isError(), result.structuredContent(), result.meta());
    }
}
