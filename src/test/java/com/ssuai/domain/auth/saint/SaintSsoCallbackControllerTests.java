package com.ssuai.domain.auth.saint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.ssuai.domain.auth.AuthExchangeCodeStore;
import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.lms.LmsSsoService;
import com.ssuai.domain.user.entity.Student;
import com.ssuai.domain.user.service.StudentService;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;
import com.ssuai.global.observability.AuthMetrics;

@ActiveProfiles("test")
@WebMvcTest(SaintSsoCallbackController.class)
@Import(AuthProperties.class)
@TestPropertySource(properties = {
        "ssuai.frontend.origin=https://ssuai.vercel.app",
        "ssuai.auth.api-base-url=https://api.ssuai.test",
        "ssuai.auth.smartid-sso-url=https://smartid.example/sso",
        "ssuai.auth.lms-sso-wait=300ms"
})
class SaintSsoCallbackControllerTests {

    private static final String STATE = "7QTE6epsSc-c6zkJh4fFuYQlJPlrB-9FMFR2oRyuybQ";

    private final MockMvc mockMvc;
    private final SaintSsoCallbackController controller;

    @MockitoBean
    private AuthMetrics authMetrics;

    @MockitoBean
    private SaintSsoService saintSsoService;

    @MockitoBean
    private LmsSsoService lmsSsoService;

    @MockitoBean
    private StudentService studentService;

    @MockitoBean
    private AuthExchangeCodeStore authExchangeCodeStore;

    @Autowired
    SaintSsoCallbackControllerTests(MockMvc mockMvc, SaintSsoCallbackController controller) {
        this.mockMvc = mockMvc;
        this.controller = controller;
    }

    @Test
    void ssoInitRedirectsToSmartidWithEncodedApiReturnUrl() throws Exception {
        String expectedReturn = URLEncoder.encode(
                "https://api.ssuai.test/api/auth/saint/sso-callback?state=" + STATE,
                StandardCharsets.UTF_8);

        mockMvc.perform(get("/api/auth/saint/sso-init").param("state", STATE))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl(
                        "https://smartid.example/sso?apiReturnUrl=" + expectedReturn));

        verifyNoInteractions(saintSsoService, studentService, authExchangeCodeStore);
    }

    @Test
    void ssoInitWithoutStateSendsTheBrowserBackToStartAgain() throws Exception {
        mockMvc.perform(get("/api/auth/saint/sso-init"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("https://ssuai.vercel.app/auth/login?restart=1"));
        // Not the restart page again: a state the page made but we reject must not loop.
        mockMvc.perform(get("/api/auth/saint/sso-init").param("state", "not-a-sha256"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("https://ssuai.vercel.app/auth/return?error=login_restart"));

        verifyNoInteractions(authMetrics);
    }

    @Test
    void ssoCallbackReadsTheTokenSmartIdGluesOntoTheState() throws Exception {
        Student student = new Student("20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one+shot=", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학")).thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");

        // What SmartID really sends: "?sToken=..&sIdno=.." appended after our "?state=..".
        // URI.create: a String template would encode the percent signs a second time.
        mockMvc.perform(get(URI.create("/api/auth/saint/sso-callback?state=" + STATE
                        + "?sToken=st-one%2Bshot%3D&sIdno=20231234")))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("/auth/return?code=one-time-code")));

        verify(authExchangeCodeStore).issue("20231234", STATE);
    }

    @Test
    void ssoCallbackWithoutAStateSpendsNoTokenAndIssuesNoCode() throws Exception {
        mockMvc.perform(get("/api/auth/saint/sso-callback")
                        .param("sToken", "st-one-shot")
                        .param("sIdno", "20231234"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("/auth/return?error=login_restart")));
        mockMvc.perform(get("/api/auth/saint/sso-callback")
                        .param("state", "not-a-sha256")
                        .param("sToken", "st-one-shot")
                        .param("sIdno", "20231234"))
                .andExpect(content().string(Matchers.containsString("/auth/return?error=login_restart")));

        verifyNoInteractions(saintSsoService, studentService, authExchangeCodeStore);
    }

    @Test
    void ssoCallbackHappyPathReturnsCodeInUrlAndNoSetCookie() throws Exception {
        Student student = new Student(
                "20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one-shot", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학"))
                .thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE)
                        .param("sToken", "st-one-shot")
                        .param("sIdno", "20231234"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(Matchers.containsString(
                        "https://ssuai.vercel.app/auth/return?code=one-time-code")))
                .andExpect(header().doesNotExist("Set-Cookie"))
                .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));

        verify(authExchangeCodeStore).issue("20231234", STATE);
        verify(lmsSsoService).store(any(), eq("20231234"), isNull());
    }

    @Test
    void stalledLmsSignOnIsStoppedAndDoesNotHoldTheWebSignIn() throws Exception {
        Student student = new Student(
                "20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one-shot", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학"))
                .thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");
        CountDownLatch lmsStopped = new CountDownLatch(1);
        when(lmsSsoService.signOn("st-one-shot", "20231234")).thenAnswer(invocation -> {
            try {
                new CountDownLatch(1).await();  // the LMS never answers
            } catch (InterruptedException stopped) {
                lmsStopped.countDown();
            }
            return null;
        });

        long started = System.nanoTime();
        ResponseEntity<String> response = controller.ssoCallback("st-one-shot", "20231234", STATE);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.getBody()).contains("/auth/return?code=one-time-code");
        assertThat(elapsedMs).isLessThan(5_000);
        assertThat(lmsStopped.await(5, TimeUnit.SECONDS)).isTrue();
        verify(lmsSsoService, never()).store(any(), anyString(), any());
    }

    @Test
    void errorInsideLmsSignOnDoesNotFailTheWebSignIn() {
        Student student = new Student(
                "20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one-shot", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학"))
                .thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");
        when(lmsSsoService.signOn("st-one-shot", "20231234"))
                .thenThrow(new NoClassDefFoundError("broken LMS dependency"));

        ResponseEntity<String> response = controller.ssoCallback("st-one-shot", "20231234", STATE);

        assertThat(response.getBody()).contains("/auth/return?code=one-time-code");
    }

    @Test
    void failureWhileStoringTheLmsSessionDoesNotFailTheWebSignIn() {
        Student student = new Student(
                "20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one-shot", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학"))
                .thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");
        org.mockito.Mockito.doThrow(new NoClassDefFoundError("broken store dependency"))
                .when(lmsSsoService).store(any(), eq("20231234"), isNull());

        ResponseEntity<String> response = controller.ssoCallback("st-one-shot", "20231234", STATE);

        assertThat(response.getBody()).contains("/auth/return?code=one-time-code");
    }

    @Test
    void ssoCallbackSuccessResponseEntityCarriesNoSetCookie() {
        Student student = new Student(
                "20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(saintSsoService.authenticate("st-one-shot", "20231234"))
                .thenReturn(new UsaintAuthResult("20231234", "홍길동", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20231234", "홍길동", "컴퓨터학부", "재학"))
                .thenReturn(student);
        when(authExchangeCodeStore.issue("20231234", STATE)).thenReturn("one-time-code");

        ResponseEntity<String> response = controller.ssoCallback("st-one-shot", "20231234", STATE);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE))
                .isEqualTo("text/html; charset=UTF-8");
        assertThat(response.getHeaders().getFirst(HttpHeaders.SET_COOKIE)).isNull();
        assertThat(response.getBody()).contains("/auth/return?code=one-time-code");
    }

    @Test
    void ssoCallbackAuthFailedReturns200HtmlWithAuthFailedQueryAndNoSetCookie() throws Exception {
        when(saintSsoService.authenticate(anyString(), anyString()))
                .thenThrow(new SaintAuthFailedException("phase 1 marker missing"));

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE)
                        .param("sToken", "bad").param("sIdno", "20231234"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html"))
                .andExpect(content().string(Matchers.containsString(
                        "https://ssuai.vercel.app/auth/return?error=auth_failed")))
                .andExpect(header().doesNotExist("Set-Cookie"));

        verifyNoInteractions(studentService, authExchangeCodeStore);
    }

    @Test
    void ssoCallbackPortalUnavailableReturns200HtmlWithPortalQuery() throws Exception {
        when(saintSsoService.authenticate(anyString(), anyString()))
                .thenThrow(new SaintPortalUnavailableException("missing identity cells"));

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE)
                        .param("sToken", "ok").param("sIdno", "20231234"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString(
                        "https://ssuai.vercel.app/auth/return?error=portal_unavailable")))
                .andExpect(header().doesNotExist("Set-Cookie"));

        verifyNoInteractions(authExchangeCodeStore);
    }

    @Test
    void ssoCallbackUnknownExceptionReturns200HtmlWithUnknownQuery() throws Exception {
        when(saintSsoService.authenticate(anyString(), anyString()))
                .thenThrow(new RuntimeException("unexpected"));

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE)
                        .param("sToken", "ok").param("sIdno", "20231234"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString(
                        "https://ssuai.vercel.app/auth/return?error=unknown")))
                .andExpect(header().doesNotExist("Set-Cookie"));

        verifyNoInteractions(authExchangeCodeStore);
    }

    @Test
    void ssoCallbackMissingParamsTreatedAsAuthFailure() throws Exception {
        when(saintSsoService.authenticate(isNull(), isNull()))
                .thenThrow(new SaintAuthFailedException("sToken is required"));

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString(
                        "https://ssuai.vercel.app/auth/return?error=auth_failed")))
                .andExpect(header().doesNotExist("Set-Cookie"));
    }

    @Test
    void ssoCallbackNeverIssuesExchangeCodeOnAnyErrorBranch() throws Exception {
        when(saintSsoService.authenticate(anyString(), anyString()))
                .thenThrow(new SaintAuthFailedException("bad token"));

        mockMvc.perform(get("/api/auth/saint/sso-callback").param("state", STATE)
                        .param("sToken", "bad").param("sIdno", "20231234"))
                .andExpect(status().isOk());

        verify(authExchangeCodeStore, never()).issue(anyString(), any());
    }
}
