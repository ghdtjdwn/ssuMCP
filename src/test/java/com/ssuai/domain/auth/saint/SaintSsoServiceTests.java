package com.ssuai.domain.auth.saint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.SchoolSignInGate;
import com.ssuai.domain.saint.connector.RusaintAuthenticatedSession;
import com.ssuai.domain.saint.connector.RusaintClient;
import com.ssuai.domain.saint.connector.RusaintClientException;
import com.ssuai.domain.saint.dto.ChapelInfo;
import com.ssuai.domain.saint.dto.GraduationStatus;
import com.ssuai.domain.saint.dto.GradesResponse;
import com.ssuai.domain.saint.dto.ScheduleResponse;
import com.ssuai.domain.saint.dto.ScholarshipEntry;
import com.ssuai.global.exception.SaintAuthFailedException;
import com.ssuai.global.exception.SaintPortalUnavailableException;

class SaintSsoServiceTests {

    private static final Instant T0 = Instant.parse("2026-05-16T10:00:00Z");

    private SaintSessionStore sessionStore;
    private StubRusaintClient rusaintClient;
    private SaintSsoService service;

    @BeforeEach
    void setUp() {
        SaintSessionProperties sessionProps = new SaintSessionProperties();
        sessionProps.setTtl(Duration.ofMinutes(30));
        sessionProps.setEncryptionKey("");
        sessionStore = new SaintSessionStore(
                sessionProps, Clock.fixed(T0, ZoneOffset.UTC), new SecureRandom());
        rusaintClient = new StubRusaintClient();
        service = new SaintSsoService(sessionStore, rusaintClient, new SchoolSignInGate(8, Duration.ofSeconds(5)));
    }

    @Test
    void signInPastTheConcurrentBoundIsRefusedWithoutCallingTheSchool() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        rusaintClient.entered = entered;
        rusaintClient.release = release;
        SaintSsoService gated = new SaintSsoService(
                sessionStore, rusaintClient, new SchoolSignInGate(1, Duration.ofMillis(50)));
        Thread first = Thread.ofVirtual().start(() -> gated.authenticate("first", "20231234"));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        assertThatThrownBy(() -> gated.authenticate("second", "20239999"))
                .isInstanceOf(SaintPortalUnavailableException.class);
        assertThat(rusaintClient.callCount).isEqualTo(1);

        release.countDown();
        first.join(5_000);
        rusaintClient.entered = null;
        rusaintClient.release = null;
        gated.authenticate("third", "20239999");
        assertThat(rusaintClient.callCount).isEqualTo(2);
    }

    @Test
    void authenticateUsesRusaintTokenFlowAndStoresSessionJson() {
        UsaintAuthResult result = service.authenticate("sToken-one-shot", "20231234");

        assertThat(result.studentId()).isEqualTo("20231234");
        assertThat(result.name()).isEqualTo("테스트");
        assertThat(result.major()).isEqualTo("컴퓨터학부");
        assertThat(result.enrollmentStatus()).isNull();
        assertThat(rusaintClient.lastStudentId).isEqualTo("20231234");
        assertThat(rusaintClient.lastToken).isEqualTo("sToken-one-shot");
        assertThat(sessionStore.cookies("20231234"))
                .hasValueSatisfying(cookies -> {
                    assertThat(cookies.rawCookieHeader()).isEqualTo("{\"rusaint\":\"session\"}");
                    assertThat(cookies.sessionJson()).isEqualTo("{\"rusaint\":\"session\"}");
                });
    }

    @Test
    void blankInputIsRejectedBeforeRusaintCall() {
        assertThatThrownBy(() -> service.authenticate("  ", "20231234"))
                .isInstanceOf(SaintAuthFailedException.class)
                .hasMessageContaining("sToken");
        assertThatThrownBy(() -> service.authenticate("token", null))
                .isInstanceOf(SaintAuthFailedException.class)
                .hasMessageContaining("sIdno");

        assertThat(rusaintClient.callCount).isZero();
    }

    @Test
    void rusaintFailureFailsAuthAndDoesNotStoreSession() {
        rusaintClient.failure = new RuntimeException("upstream");

        assertThatThrownBy(() -> service.authenticate("bad", "20231234"))
                .isInstanceOf(SaintAuthFailedException.class)
                .hasMessageContaining("rusaint token authentication failed");
        assertThat(sessionStore.cookies("20231234")).isEmpty();
    }

    @Test
    void portalTimeoutDuringSignInIsReportedAsUnavailable() {
        rusaintClient.failure = new TimeoutException("Timed out waiting for 90000 ms");

        assertThatThrownBy(() -> service.authenticate("sToken-one-shot", "20231234"))
                .isInstanceOf(SaintPortalUnavailableException.class);
    }

    private static final class StubRusaintClient implements RusaintClient {
        private int callCount;
        private Exception failure;
        private String lastStudentId;
        private String lastToken;
        private volatile CountDownLatch entered;
        private volatile CountDownLatch release;

        @Override
        public RusaintAuthenticatedSession authenticateWithToken(String studentId, String ssoToken) {
            callCount++;
            lastStudentId = studentId;
            lastToken = ssoToken;
            if (entered != null) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                throw new RusaintClientException("stub failure", failure);
            }
            return new RusaintAuthenticatedSession(
                    studentId,
                    "테스트",
                    "컴퓨터학부",
                    null,
                    "{\"rusaint\":\"session\"}");
        }

        @Override
        public ScheduleResponse fetchSchedule(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GradesResponse fetchGrades(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChapelInfo fetchChapelInfo(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChapelInfo fetchChapelInfo(String studentId, String sessionJson, Integer year, String semester) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int countChapelPassedSemesters(String studentId, String sessionJson, int entryYear) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GraduationStatus fetchGraduationRequirements(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ScholarshipEntry> fetchScholarships(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }
    }
}
