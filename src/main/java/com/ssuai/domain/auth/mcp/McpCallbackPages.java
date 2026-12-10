package com.ssuai.domain.auth.mcp;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** The browser page the SmartID (SAINT, LMS) MCP login callbacks end on. */
final class McpCallbackPages {

    private McpCallbackPages() {
    }

    static ResponseEntity<String> completion(boolean success, String message) {
        return page(success ? "로그인 완료" : "로그인 실패", success, message, success);
    }

    /**
     * The page for a callback whose one-time state was already used (a double-sent request, a reload,
     * the link opened in a second browser). It only reports how that use ended; it logs nobody in.
     */
    static ResponseEntity<String> repeated(McpAuthStateStore.Use use) {
        return switch (use) {
            case LINKED -> page("로그인 완료", true,
                    "이미 인증이 완료되었습니다. 이 창을 닫고 MCP 클라이언트로 돌아가 다시 요청하세요.", false);
            case IN_PROGRESS -> page("로그인 처리 중", true,
                    "로그인을 처리하고 있습니다. 잠시 후 MCP 클라이언트로 돌아가 다시 요청하세요.", false);
            case FAILED -> page("로그인 실패", false,
                    "이 로그인 링크는 이미 사용되었고 로그인에 실패했습니다. start_auth를 다시 호출해주세요.", false);
        };
    }

    private static ResponseEntity<String> page(String title, boolean ok, String message, boolean credentialNotice) {
        String html = "<!DOCTYPE html><html lang=\"ko\"><head>"
                + "<meta charset=\"UTF-8\">"
                + "<title>" + title + "</title>"
                + "<style>body{font-family:sans-serif;text-align:center;padding:40px}"
                + ".ok{color:#2563eb}.err{color:#dc2626}</style>"
                + "</head><body>"
                + "<h2 class=\"" + (ok ? "ok" : "err") + "\">" + title + "</h2>"
                + "<p>" + escapeHtml(message) + "</p>"
                + (credentialNotice ? "<p style=\"color:#059669;font-weight:600;margin-top:20px\">"
                        + "🔒 입력하신 로그인 정보는 서버에 저장되지 않습니다.</p>" : "")
                + "</body></html>";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_HTML_VALUE + "; charset=UTF-8")
                .body(html);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
