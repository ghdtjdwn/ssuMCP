package com.ssuai.domain.auth.mcp;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** The browser page the SmartID (SAINT, LMS) MCP login callbacks end on. */
final class McpCallbackPages {

    /** The callback refused because this browser holds no proof it pressed "continue" for this state. */
    static final String UNCONFIRMED = "이 브라우저에서 확인 화면을 거치지 않은 연결입니다. 학교 로그인을 마칠 브라우저에서 AI 도구가 준 링크를 다시 열고, "
            + "확인 화면에서 「계속」을 눌러 주세요. 다른 사람이 보낸 링크라면 열지 마세요.";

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

    /**
     * The warning a sign-in link shows before it leaves for the school SSO. Continuing is a same-origin
     * form POST back to {@code action}, so a link preview, prefetch or redirect never starts a login.
     * Cancelling only reveals a "nothing was connected" note (CSS {@code :target}, no script).
     */
    static ResponseEntity<String> confirm(String providerLabel, String action, String state) {
        String provider = escapeHtml(providerLabel);
        String html = "<!DOCTYPE html><html lang=\"ko\"><head>"
                + "<meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
                // The edge sends Referrer-Policy: no-referrer, under which a browser posts this
                // form with "Origin: null" and the CSRF guard would refuse our own page.
                + "<meta name=\"referrer\" content=\"same-origin\">"
                + "<title>AI 도구 연결 확인</title>"
                + "<style>body{font-family:sans-serif;text-align:center;padding:40px;max-width:520px;margin:auto}"
                + ".ok{color:#2563eb}.err{color:#dc2626}"
                + "button{background:#2563eb;color:#fff;border:0;border-radius:6px;padding:12px 20px;"
                + "font-size:16px;cursor:pointer}"
                + "#cancel{display:none}#cancel:target{display:block}#cancel:target+div{display:none}</style>"
                + "</head><body>"
                + "<div id=\"cancel\"><h2>연결하지 않았습니다</h2>"
                + "<p>아무것도 연결되지 않았습니다. 이 창을 닫아도 됩니다.</p></div>"
                + "<div><h2 class=\"err\">" + provider + " 계정을 AI 도구에 연결할까요?</h2>"
                + "<p>이 링크는 내 " + provider + " 계정을 AI 도구(ChatGPT, Claude 등)에 최대 7일 동안 연결합니다. "
                + "연결되면 그 AI 도구가 내 성적, 시간표, LMS 정보를 읽고 도서관 좌석을 예약할 수 있습니다.</p>"
                + "<p><strong>방금 내가 직접 AI 도구와의 대화에서 연결을 요청한 경우에만 계속하세요.</strong></p>"
                + "<p class=\"err\">다른 사람이 보내준 링크라면 계속하지 말고 이 창을 닫으세요. "
                + "계속하면 그 사람이 내 학교 계정 정보를 볼 수 있습니다.</p>"
                + "<form method=\"post\" action=\"" + escapeHtml(action) + "\">"
                + "<input type=\"hidden\" name=\"state\" value=\"" + escapeHtml(state) + "\">"
                + "<button type=\"submit\">내가 요청한 연결이 맞아요 — 계속</button></form>"
                + "<p><a href=\"#cancel\">취소</a></p></div>"
                + "</body></html>";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_HTML_VALUE + "; charset=UTF-8")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(html);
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
                        + "🔒 비밀번호는 이 서버에 저장되지 않습니다.</p>" : "")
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
