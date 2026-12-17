package com.ssuai.domain.auth.mcp;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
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
import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsLoginProfile;
import com.ssuai.domain.auth.lms.LmsSsoService;

import com.ssuai.global.access.AccessLog;
import com.ssuai.global.exception.LmsAuthFailedException;
import com.ssuai.global.observability.AuthMetrics;

@ActiveProfiles("test")
@WebMvcTest(McpLmsAuthController.class)
@Import({AuthProperties.class, McpAuthUrlFactory.class, McpAuthProperties.class, McpLinkCookie.class})
@TestPropertySource(properties = {
        "ssuai.auth.api-base-url=https://api.ssuai.test",
        "ssuai.auth.smartid-sso-url=https://smartid.example/sso",
})
class McpLmsAuthControllerTests {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthMetrics authMetrics;

    @MockitoBean
    private LmsSsoService lmsSsoService;

    @MockitoBean
    private McpAuthService mcpAuthService;

    @MockitoBean
    private McpProviderCredentialService credentialService;

    @MockitoBean
    private LmsLoginProfile loginProfile;

    private static final McpAuthSessionId SESSION_ID = new McpAuthSessionId("test-session-lms");
    private static final Instant EXPIRES = Instant.parse("2026-05-18T11:00:00Z");

    @BeforeEach
    void liveOwner() {
        when(mcpAuthService.find(SESSION_ID.value())).thenReturn(Optional.of(
                new McpAuthSession(SESSION_ID, Instant.EPOCH, EXPIRES, java.util.Map.of())));
        when(mcpAuthService.linkProviderIfCurrentAttempt(
                org.mockito.ArgumentMatchers.eq(SESSION_ID),
                org.mockito.ArgumentMatchers.eq(McpProviderType.LMS),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyLong())).thenReturn(true);
    }

    private void pending(String state, McpProviderType provider) {
        when(mcpAuthService.peekState(state)).thenReturn(Optional.of(
                new McpAuthStateEntry(state, SESSION_ID, provider, EXPIRES, 1L)));
    }

    /** The cookie the warning page's "continue" leaves in this browser for {@code state}. */
    private static Cookie link(String state) {
        return new Cookie(McpLinkCookie.LMS, McpLinkCookie.hash(state));
    }

    @Test
    void confirmLeavesAProofCookieScopedToTheLmsCallback() throws Exception {
        pending("somestate", McpProviderType.LMS);

        mockMvc.perform(post("/api/mcp/auth/lms/start")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("state", "somestate"))
                .andExpect(status().isFound())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(cookie().value("ssuai_mcp_link_lms", "cmvcXtZ-51lDMCrq2hH67h0TLXcNcOIBNXhWj85isLo"))
                .andExpect(cookie().path("ssuai_mcp_link_lms", "/api/mcp/auth/lms/callback"))
                .andExpect(cookie().maxAge("ssuai_mcp_link_lms", 600))
                .andExpect(cookie().httpOnly("ssuai_mcp_link_lms", true))
                .andExpect(cookie().sameSite("ssuai_mcp_link_lms", "Lax"))
                .andExpect(cookie().doesNotExist("ssuai_mcp_link_saint"));
    }

    @Test
    void callbackWithoutTheProofCookieIsRefusedBeforeTheStateOrTheSchool() throws Exception {
        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "fresh"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("이 브라우저에서 확인 화면을 거치지 않은 연결입니다.")));
        // A SAINT proof for the same state does not open the LMS callback.
        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "fresh")
                        .cookie(new Cookie(McpLinkCookie.SAINT, McpLinkCookie.hash("fresh")), link("other")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("확인 화면을 거치지 않은 연결입니다.")));

        verify(mcpAuthService, never()).consumeState(any());
        verify(mcpAuthService, never()).previousCallback(any());
        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
        verify(authMetrics, org.mockito.Mockito.times(2))
                .result(McpProviderType.LMS, AuthMetrics.Channel.MCP, false, null, null, null);
    }

    @Test
    void startShowsTheWarningWithoutRedirectingOrConsumingTheState() throws Exception {
        pending("somestate", McpProviderType.LMS);

        mockMvc.perform(get("/api/mcp/auth/lms/start").param("state", "somestate"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().string(containsString("LMS 계정을 AI 도구에 연결할까요?")))
                .andExpect(content().string(containsString(
                        "<form method=\"post\" action=\"/api/mcp/auth/lms/start\">"
                                + "<input type=\"hidden\" name=\"state\" value=\"somestate\">")));

        verify(mcpAuthService, never()).consumeState(any());
        verify(authMetrics, never()).start(any(), any());
    }

    @Test
    void startWithAnExpiredOrForeignStateShowsTheFailurePage() throws Exception {
        when(mcpAuthService.peekState("expired-state")).thenReturn(Optional.empty());
        pending("saint-state", McpProviderType.SAINT);

        for (String state : new String[] {"expired-state", "saint-state"}) {
            mockMvc.perform(get("/api/mcp/auth/lms/start").param("state", state))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(content().string(containsString("로그인 실패")))
                    .andExpect(content().string(not(containsString("<form"))));
        }
    }

    @Test
    void confirmRedirectsToSmartIdAsStartDidBefore() throws Exception {
        pending("somestate", McpProviderType.LMS);

        mockMvc.perform(post("/api/mcp/auth/lms/start")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("state", "somestate"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "https://smartid.example/sso?apiReturnUrl="
                        + "https%3A%2F%2Fapi.ssuai.test%2Fapi%2Fmcp%2Fauth%2Flms%2Fcallback%3Fstate%3Dsomestate"));

        verify(authMetrics).start(McpProviderType.LMS, AuthMetrics.Channel.MCP);
        verify(mcpAuthService, never()).consumeState(any());
    }

    @Test
    void confirmWithAnExpiredStateShowsTheFailurePageInsteadOfRedirecting() throws Exception {
        when(mcpAuthService.peekState("expired-state")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/mcp/auth/lms/start")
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

        mockMvc.perform(get("/api/mcp/auth/lms/callback"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void callbackWithExpiredStateReturnsErrorPage() throws Exception {
        when(mcpAuthService.consumeState("expired")).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "t").param("sIdno", "s").param("state", "expired").cookie(link("expired")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void repeatOfASuccessfullyUsedStateShowsAlreadyDoneWithoutLoggingInAgain() throws Exception {
        when(mcpAuthService.consumeState("used")).thenReturn(Optional.empty());
        when(mcpAuthService.previousCallback("used")).thenReturn(Optional.of(McpAuthStateStore.Use.LINKED));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "t").param("sIdno", "20231234").param("state", "used").cookie(link("used")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("이미 인증이 완료되었습니다")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("20231234"))));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
        verify(mcpAuthService, never()).linkProviderIfCurrentAttempt(any(), any(), anyString(), anyLong());
        org.mockito.Mockito.verifyNoInteractions(authMetrics);

        // Without the proof cookie the same repeat reveals nothing about how the earlier use ended.
        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "t").param("sIdno", "20231234").param("state", "used"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("이미 인증이 완료되었습니다"))))
                .andExpect(content().string(containsString("확인 화면을 거치지 않은 연결입니다.")));
        verify(mcpAuthService, org.mockito.Mockito.times(1)).previousCallback("used");
    }

    @Test
    void consumedCallbackRecordsItsOutcome() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("fresh", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("fresh")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "fresh").cookie(link("fresh")))
                .andExpect(status().isOk());

        verify(mcpAuthService).finishCallback("fresh", true);
    }

    @Test
    void successfulLoginPassesTheCanvasNameToTheLoginRecord() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("named", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("named")).thenReturn(Optional.of(entry));
        LmsCookies cookies = new LmsCookies("xn_api_token=x");
        when(lmsSsoService.authenticateForSession(eq("tok"), eq("20231234"), anyString())).thenReturn(cookies);
        when(loginProfile.of(cookies)).thenReturn(new AccessLog.Profile("김숭실", null));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "named").cookie(link("named")))
                .andExpect(status().isOk());

        verify(authMetrics).result(McpProviderType.LMS, AuthMetrics.Channel.MCP, true, "20231234",
                SESSION_ID.value(), new AccessLog.Profile("김숭실", null));
    }

    @Test
    void doubleQuestionMarkStateIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sIdno", "20231234")
                        .param("state", "valid-state?sToken=tok").cookie(link("valid-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("valid-state");
        verify(lmsSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.LMS), anyString(), eq(1L));
    }

    @Test
    void doubleQuestionMarkStateWithIdnoAndTokenIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("state", "valid-state?sIdno=20231234&sToken=tok").cookie(link("valid-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("valid-state");
        verify(lmsSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.LMS), anyString(), eq(1L));
    }

    @Test
    void normalStateIsHandled() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("normal-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("normal-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "normal-state").cookie(link("normal-state")))
                .andExpect(status().isOk());

        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(mcpAuthService).consumeState(stateCaptor.capture());
        org.assertj.core.api.Assertions.assertThat(stateCaptor.getValue()).isEqualTo("normal-state");
        verify(lmsSsoService).authenticateForSession(eq("tok"), eq("20231234"), anyString());
    }

    @Test
    void callbackWithProviderMismatchReturnsErrorPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.SAINT, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "t").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void callbackWithMissingSIdnoReturnsErrorPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
    }

    @Test
    void callbackWithBlankSIdnoReturnsErrorPage() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "  ").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")));

        verify(lmsSsoService, never()).authenticateForSession(any(), any(), any());
        verify(mcpAuthService, never()).linkProviderIfCurrentAttempt(
                any(), any(), any(), anyLong());
    }

    @Test
    void callbackAuthFailureReturnsErrorPageWithoutLinking() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));
        doThrow(new LmsAuthFailedException("bad token"))
                .when(lmsSsoService).authenticateForSession(any(), any(), any());

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "bad").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 실패")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("bad token"))));

        verify(mcpAuthService, never()).linkProviderIfCurrentAttempt(
                any(), any(), any(), anyLong());
    }

    @Test
    void callbackSuccessLinksProviderWithTrimmedSIdno() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", " 20231234 ").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("로그인 완료")));

        verify(mcpAuthService).linkProviderIfCurrentAttempt(
                eq(SESSION_ID), eq(McpProviderType.LMS), anyString(), eq(1L));
    }

    @Test
    void callbackSuccessPageDoesNotContainStudentId() throws Exception {
        McpAuthStateEntry entry = new McpAuthStateEntry("valid-state", SESSION_ID, McpProviderType.LMS, EXPIRES, 1L);
        when(mcpAuthService.consumeState("valid-state")).thenReturn(Optional.of(entry));

        mockMvc.perform(get("/api/mcp/auth/lms/callback")
                        .param("sToken", "tok").param("sIdno", "20231234").param("state", "valid-state").cookie(link("valid-state")))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("20231234"))));
    }
}
