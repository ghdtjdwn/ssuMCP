package com.ssuai.domain.auth.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Optional;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.ssuai.domain.auth.AuthExchangeCodeStore;
import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.user.entity.Student;
import com.ssuai.domain.user.service.StudentService;
import com.ssuai.global.auth.AuthAttributes;
import com.ssuai.global.auth.InvalidJwtException;
import com.ssuai.global.auth.JwtClaims;
import com.ssuai.global.auth.JwtProperties;
import com.ssuai.global.auth.JwtProvider;
import com.ssuai.global.auth.JwtTokenType;
import com.ssuai.global.auth.RefreshTokenDenylist;

@ActiveProfiles("test")
@WebMvcTest(AuthController.class)
@Import({AuthProperties.class, JwtProperties.class})
@TestPropertySource(properties = {
        "ssuai.auth.refresh-cookie.name=ssuai_refresh",
        "ssuai.auth.refresh-cookie.path=/api/auth",
        "ssuai.auth.refresh-cookie.secure=true",
        "ssuai.auth.refresh-cookie.same-site=Lax",
        "ssuai.jwt.access-ttl=15m",
        "ssuai.jwt.refresh-ttl=14d"
})
class AuthControllerTests {

    /** base64url SHA-256 of "test-nonce". */
    private static final String STATE = "7QTE6epsSc-c6zkJh4fFuYQlJPlrB-9FMFR2oRyuybQ";

    private final MockMvc mockMvc;

    @MockitoBean
    private StudentService studentService;

    @MockitoBean
    private JwtProvider jwtProvider;

    @MockitoBean
    private RefreshTokenDenylist refreshTokenDenylist;

    @MockitoBean
    private AuthExchangeCodeStore authExchangeCodeStore;

    @Autowired
    AuthControllerTests(MockMvc mockMvc) {
        this.mockMvc = mockMvc;
    }

    // ---------- /api/auth/exchange ----------

    @Test
    void exchangeHappyPathReturns200WithAccessTokenAndRefreshCookie() throws Exception {
        Student student = new Student("20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(authExchangeCodeStore.consume("one-time-code")).thenReturn(Optional.of(new AuthExchangeCodeStore.Issued("20231234", STATE)));
        when(studentService.findById("20231234")).thenReturn(Optional.of(student));
        when(jwtProvider.issueAccess(student)).thenReturn("new.access.jwt");
        when(jwtProvider.issueRefresh(student)).thenReturn("new.refresh.jwt");

        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"one-time-code\",\"nonce\":\"test-nonce\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").value("new.access.jwt"))
                .andExpect(jsonPath("$.data.accessTtlSeconds").value(900))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(header().string("Set-Cookie",
                        containsString("ssuai_refresh=new.refresh.jwt")))
                .andExpect(header().string("Set-Cookie", containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", containsString("Secure")))
                .andExpect(header().string("Set-Cookie", containsString("SameSite=Lax")))
                .andExpect(header().string("Set-Cookie", containsString("Path=/api/auth")));
    }

    @Test
    void exchangeRefusesACodeFromALoginThisBrowserDidNotStart() throws Exception {
        // A fresh answer per call: each refused attempt still consumes the code.
        when(authExchangeCodeStore.consume("one-time-code"))
                .thenAnswer(call -> Optional.of(new AuthExchangeCodeStore.Issued("20231234", STATE)));
        for (String body : new String[] {
                "{\"code\":\"one-time-code\"}",
                "{\"code\":\"one-time-code\",\"nonce\":\"someone-elses-nonce\"}",
                "{\"code\":\"one-time-code\",\"nonce\":\"\"}"}) {
            mockMvc.perform(post("/api/auth/exchange").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isUnauthorized())
                    .andExpect(header().doesNotExist("Set-Cookie"));
        }
        // A code issued without any state (a login that skipped sso-init's check) is refused too.
        when(authExchangeCodeStore.consume("stateless-code"))
                .thenReturn(Optional.of(new AuthExchangeCodeStore.Issued("20231234", null)));
        mockMvc.perform(post("/api/auth/exchange").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"stateless-code\",\"nonce\":\"test-nonce\"}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(studentService, jwtProvider);
    }

    @Test
    void exchangeReturns401ForInvalidOrAlreadyConsumedCode() throws Exception {
        when(authExchangeCodeStore.consume("bad-code")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"bad-code\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(studentService, jwtProvider);
    }

    @Test
    void exchangeSecondCallWithSameCodeReturns401() throws Exception {
        Student student = new Student("20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(authExchangeCodeStore.consume("single-use-code"))
                .thenReturn(Optional.of(new AuthExchangeCodeStore.Issued("20231234", STATE)))
                .thenReturn(Optional.empty());
        when(studentService.findById("20231234")).thenReturn(Optional.of(student));
        when(jwtProvider.issueAccess(student)).thenReturn("new.access.jwt");
        when(jwtProvider.issueRefresh(student)).thenReturn("new.refresh.jwt");

        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"single-use-code\",\"nonce\":\"test-nonce\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"single-use-code\",\"nonce\":\"test-nonce\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    @Test
    void exchangeReturns401WhenStudentNoLongerExists() throws Exception {
        when(authExchangeCodeStore.consume("orphan-code")).thenReturn(Optional.of(new AuthExchangeCodeStore.Issued("20239999", STATE)));
        when(studentService.findById("20239999")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"orphan-code\",\"nonce\":\"test-nonce\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(jwtProvider);
    }

    @Test
    void exchangeReturns400WhenCodeBlank() throws Exception {
        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"\"}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(authExchangeCodeStore, studentService, jwtProvider);
    }

    @Test
    void exchangeReturns400WhenCodeMissing() throws Exception {
        mockMvc.perform(post("/api/auth/exchange")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(authExchangeCodeStore, studentService, jwtProvider);
    }

    // ---------- /api/auth/me ----------

    @Test
    void meReturnsCurrentStudentWhenAttributePresent() throws Exception {
        Student student = new Student("20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        when(studentService.findById("20231234")).thenReturn(Optional.of(student));

        mockMvc.perform(get("/api/auth/me")
                        .requestAttr(AuthAttributes.STUDENT_ID, "20231234")
                        .requestAttr(AuthAttributes.STUDENT_NAME, "홍길동"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.studentId").value("20231234"))
                .andExpect(jsonPath("$.data.name").value("홍길동"))
                .andExpect(jsonPath("$.data.major").value("컴퓨터학부"))
                .andExpect(jsonPath("$.data.enrollmentStatus").value("재학"))
                .andExpect(jsonPath("$.error").value(nullValue()));
    }

    @Test
    void meReturns401WhenAttributeMissing() throws Exception {
        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(studentService);
    }

    @Test
    void meReturns401WhenAttributeIsBlank() throws Exception {
        mockMvc.perform(get("/api/auth/me")
                        .requestAttr(AuthAttributes.STUDENT_ID, "  "))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(studentService);
    }

    @Test
    void meReturns401WhenStudentRowMissing() throws Exception {
        when(studentService.findById(anyString())).thenReturn(Optional.empty());

        mockMvc.perform(get("/api/auth/me")
                        .requestAttr(AuthAttributes.STUDENT_ID, "20239999"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    // ---------- /api/auth/refresh ----------

    @Test
    void refreshIssuesNewAccessAndRotatesRefreshCookie() throws Exception {
        Student student = new Student("20231234", "홍길동", "컴퓨터학부", "재학", Instant.now());
        JwtClaims claims = new JwtClaims(
                "20231234", "홍길동",
                JwtTokenType.REFRESH,
                Instant.now(), Instant.now().plusSeconds(86_400),
                "refresh-jti-1");

        when(jwtProvider.parse("old.refresh.jwt", JwtTokenType.REFRESH)).thenReturn(claims);
        when(refreshTokenDenylist.isDenied("refresh-jti-1")).thenReturn(false);
        when(studentService.findById("20231234")).thenReturn(Optional.of(student));
        when(jwtProvider.issueAccess(student)).thenReturn("new.access.jwt");
        when(jwtProvider.issueRefresh(student)).thenReturn("new.refresh.jwt");

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "old.refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").value("new.access.jwt"))
                .andExpect(jsonPath("$.data.accessTtlSeconds").value(900))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(header().string("Set-Cookie",
                        containsString("ssuai_refresh=new.refresh.jwt")))
                .andExpect(header().string("Set-Cookie", containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", containsString("Secure")))
                .andExpect(header().string("Set-Cookie", containsString("SameSite=Lax")))
                .andExpect(header().string("Set-Cookie", containsString("Path=/api/auth")));
    }

    @Test
    void refreshAcceptsAReusedRefreshToken() throws Exception {
        // The reuse-denylist was removed (it was the login-outage cause): a refresh token works
        // for its full TTL even if it was already used once, because the rotated Set-Cookie does
        // not reliably replace the old cross-site cookie, so the browser legitimately re-sends it.
        Student student = new Student("20231234", "student", "컴퓨터학부", "재학", Instant.now());
        JwtClaims claims = new JwtClaims(
                "20231234", "student",
                JwtTokenType.REFRESH,
                Instant.now(), Instant.now().plusSeconds(86_400),
                "reused-jti");
        when(jwtProvider.parse("old.refresh.jwt", JwtTokenType.REFRESH)).thenReturn(claims);
        when(refreshTokenDenylist.isDenied("reused-jti")).thenReturn(false);
        when(studentService.findById("20231234")).thenReturn(Optional.of(student));
        when(jwtProvider.issueAccess(student)).thenReturn("new.access.jwt");
        when(jwtProvider.issueRefresh(student)).thenReturn("new.refresh.jwt");

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "old.refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.accessToken").value("new.access.jwt"));

        verify(refreshTokenDenylist, never()).deny(anyString(), any());
    }

    @Test
    void refreshReturns401WhenTokenWasRevokedByLogout() throws Exception {
        JwtClaims claims = new JwtClaims(
                "20231234", "student",
                JwtTokenType.REFRESH,
                Instant.now(), Instant.now().plusSeconds(86_400),
                "logged-out-jti");
        when(jwtProvider.parse("logged.out.refresh.jwt", JwtTokenType.REFRESH)).thenReturn(claims);
        when(refreshTokenDenylist.isDenied("logged-out-jti")).thenReturn(true);

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "logged.out.refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(studentService);
        verify(jwtProvider, never()).issueAccess(any());
        verify(jwtProvider, never()).issueRefresh(any());
    }

    @Test
    void refreshReturns401WhenCookieMissing() throws Exception {
        mockMvc.perform(post("/api/auth/refresh"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(jwtProvider);
    }

    @Test
    void refreshReturns401WhenCookieValueBlank() throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(jwtProvider);
    }

    @Test
    void refreshReturns401WhenTokenInvalid() throws Exception {
        when(jwtProvider.parse(eq("tampered.jwt"), eq(JwtTokenType.REFRESH)))
                .thenThrow(new InvalidJwtException("tampered"));

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "tampered.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));

        verifyNoInteractions(studentService);
    }

    @Test
    void refreshReturns401WhenStudentNoLongerExists() throws Exception {
        JwtClaims claims = new JwtClaims(
                "20231234", "홍길동",
                JwtTokenType.REFRESH,
                Instant.now(), Instant.now().plusSeconds(86_400),
                "missing-student-jti");
        when(jwtProvider.parse("ok.refresh.jwt", JwtTokenType.REFRESH)).thenReturn(claims);
        when(refreshTokenDenylist.isDenied("missing-student-jti")).thenReturn(false);
        when(studentService.findById("20231234")).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new Cookie("ssuai_refresh", "ok.refresh.jwt")))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error.code").value("UNAUTHORIZED"));
    }

    // ---------- /api/auth/logout ----------

    @Test
    void logoutClearsRefreshCookieAndReturns200() throws Exception {
        mockMvc.perform(post("/api/auth/logout"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(nullValue()))
                .andExpect(jsonPath("$.error").value(nullValue()))
                .andExpect(header().string("Set-Cookie",
                        containsString("ssuai_refresh=")))
                .andExpect(header().string("Set-Cookie",
                        containsString("Max-Age=0")))
                .andExpect(header().string("Set-Cookie", containsString("HttpOnly")))
                .andExpect(header().string("Set-Cookie", containsString("Path=/api/auth")));

        verifyNoInteractions(jwtProvider, studentService, refreshTokenDenylist);
    }

    @Test
    void logoutDeniesValidRefreshCookieAndReturns200() throws Exception {
        JwtClaims claims = new JwtClaims(
                "20231234", "student",
                JwtTokenType.REFRESH,
                Instant.now(), Instant.now().plusSeconds(86_400),
                "logout-jti");
        when(jwtProvider.parse("logout.refresh.jwt", JwtTokenType.REFRESH)).thenReturn(claims);

        mockMvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("ssuai_refresh", "logout.refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));

        verify(refreshTokenDenylist).deny("logout-jti", claims.expiresAt());
        verifyNoInteractions(studentService);
    }

    @Test
    void logoutIgnoresInvalidRefreshCookieAndReturns200() throws Exception {
        when(jwtProvider.parse("tampered.refresh.jwt", JwtTokenType.REFRESH))
                .thenThrow(new InvalidJwtException("tampered"));

        mockMvc.perform(post("/api/auth/logout")
                        .cookie(new Cookie("ssuai_refresh", "tampered.refresh.jwt")))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));

        verifyNoInteractions(refreshTokenDenylist, studentService);
    }

    @Test
    void logoutIsNoOpForAnonymousCaller() throws Exception {
        // No cookie attached — endpoint should still 200 + Set-Cookie clear.
        mockMvc.perform(post("/api/auth/logout"))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    }
}
