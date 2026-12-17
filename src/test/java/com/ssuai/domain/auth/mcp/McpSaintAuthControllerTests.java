package com.ssuai.domain.auth.mcp;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Optional;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.lms.LmsSsoService;
import com.ssuai.domain.auth.saint.SaintSsoService;
import com.ssuai.domain.auth.saint.UsaintAuthResult;
import com.ssuai.global.access.AccessLog;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.observability.AuthMetrics;

@ActiveProfiles("test")
@WebMvcTest(McpSaintAuthController.class)
@Import({AuthProperties.class, McpAuthUrlFactory.class, McpAuthProperties.class, McpLinkCookie.class})
@TestPropertySource(properties = {
        "ssuai.auth.api-base-url=https://api.ssuai.test",
        "ssuai.auth.smartid-sso-url=https://smartid.example/sso",
})
class McpSaintAuthControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthMetrics authMetrics;

    @MockitoBean
    private SaintSsoService saintSsoService;

    @MockitoBean
    private LmsSsoService lmsSsoService;

    @MockitoBean
    private McpAuthService mcpAuthService;

    @MockitoBean
    private McpProviderCredentialService credentialService;

    private static final McpAuthSessionId SESSION_ID = new McpAuthSessionId("test-session-id");
    private static final Instant EXPIRES = Instant.parse("2026-05-18T11:00:00Z");

    @BeforeEach
    void liveOwner() {
        when(mcpAuthService.find(SESSION_ID.value())).thenReturn(Optional.of(
                new McpAuthSession(SESSION_ID, Instant.EPOCH, EXPIRES, java.util.Map.of())));
        when(mcpAuthService.linkProviderIfCurrentAttempt(
                org.mockito.ArgumentMatchers.eq(SESSION_ID),
                org.mockito.ArgumentMatchers.eq(McpProviderType.SAINT),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    }

    private void pending(String state, McpProviderType provider) {
        when(mcpAuthService.peekState(state)).thenReturn(Optional.of(
                new McpAuthStateEntry(state, SESSION_ID, provider, EXPIRES, 1L)));
    }

    /** The cookie the warning page's "continue" leaves in this browser for {@code state}. */
    private static Cookie link(String state) {
        return new Cookie(McpLinkCookie.SAINT, McpLinkCookie.hash(state));
    }

    @Test
    void confirmLeavesAProofCookieScopedToTheCallback() throws Exception {
        pending("somestate", McpProviderType.SAINT);

        mockMvc.perform(post("/api/mcp/auth/saint/start")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("state", "somestate"))
                .andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(cookie().value("ssuai_mcp_link_saint", "cmvcXtZ-51lDMCrq2hH67h0TLXcNcOIBNXhWj85isLo"))
                .andExpect(cookie().path("ssuai_mcp_link_saint", "/api/mcp/auth/saint/callback"))
                .andExpect(cookie().maxAge("ssuai_mcp_link_saint", 600))
                .andExpect(cookie().httpOnly("ssuai_mcp_link_saint", true))
                .andExpect(cookie().sameSite("ssuai_mcp_link_saint", "Lax"))
                // test profile: refresh-cookie.secure=false (plain-HTTP localhost); prod sets it true.
                .andExpect(cookie().secure("ssuai_mcp_link_saint", false));
    }

    @Test
    void callbackWithoutTheProofCookieIsRefusedBeforeTheStateOrTheSchool() throws Exception {
        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("로그인 실패")))
                .andExpect(content().string(containsString("이 브라우저에서 확인 화면을 거치지 않은 연결입니다.")));
        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state")
                        .cookie(link("other-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("확인 화면에서 「계속」을 눌러 주세요.")));

        verify(mcpAuthService, never()).consumeState(any());
        verify(mcpAuthService, never()).previousCallback(any());
        verify(saintSsoService, never()).authenticateForSession(any(), any(), any());
        verify(authMetrics, org.mockito.Mockito.times(2))
                .result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, false, null, null, null);

        // The state was not used up: the browser that confirmed it still signs in.
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));
        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state")
                        .cookie(new Cookie("ssuai_mcp_link_saint", "W-9iyHY4CNzn6eQsiXcneijlhnBzQ7QUd3Ivl9C3pKU")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("로그인 완료")));
        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.SAINT), anyString(), eq(1L));
    }

    @Test
    void repeatedCallbackShowsTheEarlierOutcomeOnlyToTheBrowserThatConfirmed() throws Exception {
        when(mcpAuthService.consumeState("used")).thenReturn(Optional.empty());
        when(mcpAuthService.previousCallback("used")).thenReturn(Optional.of(McpAuthStateStore.Use.LINKED));

        mockMvc.perform(get("/api/mcp/auth/saint/callback").param("state", "used").cookie(link("used")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("이미 인증이 완료되었습니다")));
        mockMvc.perform(get("/api/mcp/auth/saint/callback").param("state", "used"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("이미 인증이 완료되었습니다"))))
                .andExpect(content().string(containsString("확인 화면을 거치지 않은 연결입니다.")));

        verify(mcpAuthService, org.mockito.Mockito.times(1)).previousCallback("used");
        verify(saintSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void startShowsTheWarningWithoutRedirectingOrConsumingTheState() throws Exception {
        pending("somestate", McpProviderType.SAINT);

        mockMvc.perform(get("/api/mcp/auth/saint/start").param("state", "somestate"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().string(containsString("u-SAINT 계정을 AI 도구에 연결할까요?")))
                .andExpect(content().string(containsString("다른 사람이 보내준 링크라면 계속하지 말고 이 창을 닫으세요.")))
                .andExpect(content().string(containsString(
                        "<form method=\"post\" action=\"/api/mcp/auth/saint/start\">"
                                + "<input type=\"hidden\" name=\"state\" value=\"somestate\">")))
                .andExpect(content().string(containsString("내가 요청한 연결이 맞아요 — 계속")))
                .andExpect(content().string(containsString("<a href=\"#cancel\">취소</a>")))
                .andExpect(content().string(not(containsString("<script"))))
                .andExpect(content().string(not(containsString("onclick"))));

        verify(mcpAuthService, never()).consumeState(any());
        verify(authMetrics, never()).start(any(), any());
    }

    @Test
    void startEscapesTheStateItEmbeds() throws Exception {
        String hostile = "x\"><script>alert(1)</script>&";
        pending(hostile, McpProviderType.SAINT);

        mockMvc.perform(get("/api/mcp/auth/saint/start").param("state", hostile))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(
                        "value=\"x&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;&amp;\"")))
                .andExpect(content().string(not(containsString("<script"))));
    }

    @Test
    void startWithAnExpiredStateShowsTheFailurePage() throws Exception {
        when(mcpAuthService.peekState("expired-state")).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/mcp/auth/saint/start").param("state", "expired-state"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().string(containsString("로그인 실패")))
                .andExpect(content().string(containsString("인증 요청이 만료되었거나 유효하지 않습니다.")))
                .andExpect(content().string(not(containsString("<form"))));

        verify(mcpAuthService, never()).consumeState(any());
    }

    @Test
    void startWithAnotherProvidersStateShowsTheFailurePage() throws Exception {
        pending("lms-state", McpProviderType.LMS);

        mockMvc.perform(get("/api/mcp/auth/saint/start").param("state", "lms-state"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("로그인 실패")))
                .andExpect(content().string(not(containsString("<form"))));
    }

    @Test
    void confirmRedirectsToSmartIdAsStartDidBefore() throws Exception {
        pending("somestate", McpProviderType.SAINT);

        mockMvc.perform(post("/api/mcp/auth/saint/start")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("state", "somestate"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://smartid.example/sso?apiReturnUrl="
                        + "https%3A%2F%2Fapi.ssuai.test%2Fapi%2Fmcp%2Fauth%2Fsaint%2Fcallback%3Fstate%3Dsomestate"));

        verify(authMetrics).start(McpProviderType.SAINT, AuthMetrics.Channel.MCP);
        verify(mcpAuthService, never()).consumeState(any());
    }

    @Test
    void confirmWithAnExpiredStateShowsTheFailurePageInsteadOfRedirecting() throws Exception {
        when(mcpAuthService.peekState("expired-state")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/mcp/auth/saint/start")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("state", "expired-state"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().string(containsString("로그인 실패")));

        verify(authMetrics, never()).start(any(), any());
    }

    @Test
    void callbackWithMissingStateReturnsErrorPage() throws Exception {
        when(mcpAuthService.consumeState(null)).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/mcp/auth/saint/callback"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(saintSsoService, never()).authenticateForSession(any(), any(), any());
        verify(authMetrics).result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, false, null, null, null);
    }

    @Test
    void callbackThatEndsInAnExceptionStillCountsAFailure() {
        when(mcpAuthService.consumeState("valid-state")).thenThrow(new IllegalStateException("db down"));

        try {
            mockMvc.perform(get("/api/mcp/auth/saint/callback").param("state", "valid-state").cookie(link("valid-state")));
        } catch (Exception ignored) {
            // The exception reaches the servlet layer; only the counter matters here.
        }

        verify(authMetrics).result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, false);
    }

    @Test
    void callbackWithExpiredStateReturnsErrorPage() throws Exception {
        when(mcpAuthService.consumeState("expired-state")).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "t").param("sIdno", "i").param("state", "expired-state").cookie(link("expired-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(saintSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void doubleQuestionMarkStateIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sIdno", "20231234")
                        .param("state", "valid-state?sToken=tok").cookie(link("valid-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("valid-state");
        verify(saintSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.SAINT), anyString(), eq(1L));
    }

    @Test
    void doubleQuestionMarkStateWithIdnoAndTokenIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("state", "valid-state?sIdno=20231234&sToken=tok").cookie(link("valid-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("valid-state");
        verify(saintSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.SAINT), anyString(), eq(1L));
    }

    @Test
    void normalStateIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("normal-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("normal-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "normal-state").cookie(link("normal-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("normal-state");
        verify(saintSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
    }

    @Test
    void callbackWithProviderMismatchReturnsErrorPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "t").param("sIdno", "i").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(saintSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void callbackSuccessLinksProviderAndReturnsSuccessPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 완료")));

        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.SAINT), anyString(), eq(1L));
        verify(authMetrics).result(McpProviderType.SAINT, AuthMetrics.Channel.MCP, true, "20231234", SESSION_ID.value(),
                new AccessLog.Profile("홍길동", "CS"));
    }

    @Test
    void callbackSaintSuccessDoesNotImplicitlyRebindLms() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk());

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
        verify(mcpAuthService, never()).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.LMS), anyString(), anyLong());
    }

    @Test
    void callbackSaintAuthFailureReturnsErrorPageWithoutLinking() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(any(), any(), any()))
                .thenThrow(new SaintAuthFailedException("invalid tokens"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "bad").param("sIdno", "bad").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("invalid tokens"))));

        verify(mcpAuthService, never()).linkProviderIfCurrentAttempt(
                any(), any(), any(), anyLong());
    }

    @Test
    void callbackPortalUnavailableReturnsErrorPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(any(), any(), any()))
                .thenThrow(new SaintPortalUnavailableException("timeout"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));
    }

    @Test
    void callbackSuccessPageDoesNotContainStudentId() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        when(saintSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString()))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "CS", "재학"));

        mockMvc.perform(get("/api/mcp/auth/saint/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("20231234"))));
    }
}
