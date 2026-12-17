package com.ssuai.domain.auth.saint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.ssuai.domain.auth.AuthExchangeCodeStore;
import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.lms.LmsSessionProperties;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.auth.lms.LmsSsoService;
import com.ssuai.domain.user.entity.Student;
import com.ssuai.domain.user.service.StudentService;
import com.ssuai.global.observability.AuthMetrics;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

/**
 * The web sign-in with the real LMS sign-on code against a slow LMS over HTTP. The school's LMS
 * cannot be slowed down to try this, so a local server stands in for it.
 */
class SaintSsoCallbackSlowLmsTests {

    private static final String STATE = "7QTE6epsSc-c6zkJh4fFuYQlJPlrB-9FMFR2oRyuybQ";

    private MockWebServer lms;
    private MockWebServer canvas;
    private LmsSessionStore sessions;

    @BeforeEach
    void setUp() throws IOException {
        lms = new MockWebServer();
        lms.start();
        canvas = new MockWebServer();
        canvas.start();
        LmsSessionProperties sessionProperties = new LmsSessionProperties();
        sessionProperties.setEncryptionKey("");
        sessions = new LmsSessionStore(sessionProperties);
    }

    @AfterEach
    void tearDown() throws IOException {
        lms.shutdown();
        canvas.shutdown();
    }

    @Test
    void stalledLmsIsAbandonedAtTheLimitAndGetsNoFurtherRequests() throws Exception {
        lms.enqueue(new MockResponse().setResponseCode(302)
                .addHeader("Set-Cookie", "LMSSESSION=lms-one; Path=/; HttpOnly")
                .setHeadersDelay(3, TimeUnit.SECONDS));
        SaintSsoCallbackController controller = controller(Duration.ofMillis(400), 1);

        long started = System.nanoTime();
        ResponseEntity<String> response = controller.ssoCallback("st-1", "20230001", STATE);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.getBody()).contains("/auth/return?code=code-20230001");
        assertThat(elapsedMs).isBetween(350L, 2_000L);
        Thread.sleep(3_500); // past the moment the stalled LMS would have answered
        assertThat(lms.getRequestCount()).isLessThanOrEqualTo(1);
        assertThat(canvas.getRequestCount()).isZero(); // the abandoned login sends nothing more
        assertThat(sessions.cookies("20230001")).isEmpty();
    }

    @Test
    void slowLmsWithinTheLimitStillLinksTheSession() {
        lms.enqueue(new MockResponse().setResponseCode(302)
                .addHeader("Set-Cookie", "LMSSESSION=lms-one; Path=/; HttpOnly")
                .setHeadersDelay(700, TimeUnit.MILLISECONDS));
        canvas.enqueue(new MockResponse().setResponseCode(200)
                .addHeader("Set-Cookie", "xn_api_token=token-one; Path=/; HttpOnly")
                .setHeadersDelay(700, TimeUnit.MILLISECONDS));
        SaintSsoCallbackController controller = controller(Duration.ofSeconds(10), 1);

        long started = System.nanoTime();
        ResponseEntity<String> response = controller.ssoCallback("st-1", "20230001", STATE);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(response.getBody()).contains("/auth/return?code=code-20230001");
        assertThat(elapsedMs).isBetween(1_400L, 8_000L);
        assertThat(sessions.cookies("20230001"))
                .hasValueSatisfying(cookies -> assertThat(cookies.rawCookieHeader()).contains("xn_api_token=token-one"));
    }

    @Test
    void manyStudentsSigningInWhileTheLmsIsStalledAllGetInAtTheLimit() throws Exception {
        int students = 40;
        for (int i = 0; i < students; i++) {
            lms.enqueue(new MockResponse().setResponseCode(302).setHeadersDelay(4, TimeUnit.SECONDS));
        }
        SaintSsoCallbackController controller = controller(Duration.ofMillis(500), students);
        ExecutorService requests = Executors.newFixedThreadPool(students);
        try {
            List<Future<Long>> results = new ArrayList<>();
            for (int i = 0; i < students; i++) {
                String studentId = "2023" + String.format("%04d", i + 1);
                Callable<Long> signIn = () -> {
                    long started = System.nanoTime();
                    ResponseEntity<String> response = controller.ssoCallback("st-" + studentId, studentId, STATE);
                    assertThat(response.getBody()).contains("/auth/return?code=code-" + studentId);
                    return (System.nanoTime() - started) / 1_000_000;
                };
                results.add(requests.submit(signIn));
            }
            long slowest = 0;
            for (Future<Long> result : results) {
                slowest = Math.max(slowest, result.get(10, TimeUnit.SECONDS));
            }
            assertThat(slowest).isLessThan(3_000L);
        } finally {
            requests.shutdownNow();
        }
        Thread.sleep(4_500);
        assertThat(lms.getRequestCount()).isLessThanOrEqualTo(students); // one each at most, none repeated
        assertThat(canvas.getRequestCount()).isZero();
        for (int i = 0; i < students; i++) {
            assertThat(sessions.cookies("2023" + String.format("%04d", i + 1))).isEmpty();
        }
    }

    private SaintSsoCallbackController controller(Duration lmsSsoWait, int students) {
        LmsSsoProperties lmsProperties = new LmsSsoProperties();
        lmsProperties.setGwCallbackUrl(lms.url("/xn-sso/gw-cb.php").toString());
        String canvasBaseUrl = canvas.url("/").toString();
        lmsProperties.setCanvasBaseUrl(canvasBaseUrl.substring(0, canvasBaseUrl.length() - 1));
        lmsProperties.setTimeout(Duration.ofSeconds(10));
        lmsProperties.setCanvasSessionEnabled(false);
        LmsSsoService lmsSsoService = new LmsSsoService(lmsProperties, sessions, new SimpleMeterRegistry());

        SaintSsoService saintSsoService = mock(SaintSsoService.class);
        StudentService studentService = mock(StudentService.class);
        AuthExchangeCodeStore codes = mock(AuthExchangeCodeStore.class);
        for (int i = 0; i < students; i++) {
            String studentId = "2023" + String.format("%04d", i + 1);
            when(saintSsoService.authenticate("st-" + (students == 1 ? "1" : studentId), studentId))
                    .thenReturn(new UsaintAuthResult(studentId, "학생", "컴퓨터학부", "재학"));
            when(studentService.upsertOnLogin(studentId, "학생", "컴퓨터학부", "재학"))
                    .thenReturn(new Student(studentId, "학생", "컴퓨터학부", "재학", Instant.now()));
            when(codes.issue(studentId, STATE)).thenReturn("code-" + studentId);
        }
        return controller(saintSsoService, lmsSsoService, studentService, codes, lmsSsoWait, true);
    }

    @Test
    void withTheSwitchOffTheLoginIsAsItWasBefore() {
        SaintSsoService saintSsoService = mock(SaintSsoService.class);
        StudentService studentService = mock(StudentService.class);
        AuthExchangeCodeStore codes = mock(AuthExchangeCodeStore.class);
        when(saintSsoService.authenticate("st-1", "20230001"))
                .thenReturn(new UsaintAuthResult("20230001", "학생", "컴퓨터학부", "재학"));
        when(studentService.upsertOnLogin("20230001", "학생", "컴퓨터학부", "재학"))
                .thenReturn(new Student("20230001", "학생", "컴퓨터학부", "재학", Instant.now()));
        when(codes.issue("20230001", null)).thenReturn("code-1");
        SaintSsoCallbackController controller = controller(
                saintSsoService, mock(LmsSsoService.class), studentService, codes, Duration.ofSeconds(5), false);

        // No state is sent to SmartID, with or without one from the page.
        assertThat(controller.ssoInit(STATE).getHeaders().getLocation().toString())
                .endsWith("apiReturnUrl=https%3A%2F%2Fapi.ssuai.test%2Fapi%2Fauth%2Fsaint%2Fsso-callback");
        assertThat(controller.ssoCallback("st-1", "20230001", null).getBody()).contains("code=code-1");
        // A login started before the switch was turned off still comes back with its state attached.
        assertThat(controller.ssoCallback(null, "20230001", STATE + "?sToken=st-1").getBody())
                .contains("code=code-1");
    }

    private static SaintSsoCallbackController controller(
            SaintSsoService saintSsoService, LmsSsoService lmsSsoService, StudentService studentService,
            AuthExchangeCodeStore codes, Duration lmsSsoWait, boolean stateRequired) {
        AuthProperties authProperties = new AuthProperties();
        authProperties.setApiBaseUrl("https://api.ssuai.test");
        authProperties.setWebLoginStateRequired(stateRequired);
        return new SaintSsoCallbackController(
                saintSsoService, lmsSsoService, studentService, codes, authProperties,
                mock(AuthMetrics.class), "https://ssuai.vercel.app", lmsSsoWait);
    }
}
