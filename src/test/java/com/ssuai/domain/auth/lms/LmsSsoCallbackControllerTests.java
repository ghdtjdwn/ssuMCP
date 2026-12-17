package com.ssuai.domain.auth.lms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import com.ssuai.domain.auth.AuthProperties;
import com.ssuai.domain.auth.SchoolSignInGate;
import com.ssuai.global.observability.AuthMetrics;

class LmsSsoCallbackControllerTests {

    @Test
    void signInPastTheConcurrentBoundGoesToTheFailedSignInPageWithoutCallingTheLms() throws Exception {
        LmsSsoService lmsSsoService = mock(LmsSsoService.class);
        SchoolSignInGate gate = new SchoolSignInGate(1, Duration.ofMillis(50));
        LmsSsoCallbackController controller = new LmsSsoCallbackController(
                lmsSsoService, new AuthProperties(), mock(AuthMetrics.class), mock(LmsLoginProfile.class),
                gate, "https://ssuai.example");
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread other = Thread.ofVirtual().start(() -> gate.run(() -> {
            holding.countDown();
            try {
                return release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return false;
            }
        }));
        assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();

        ResponseEntity<Void> response = controller.ssoCallback("token", "20231234");

        assertThat(response.getStatusCode().value()).isEqualTo(302);
        assertThat(response.getHeaders().getLocation())
                .hasToString("https://ssuai.example/auth/return?error=lms_unknown");
        verifyNoInteractions(lmsSsoService);
        release.countDown();
        other.join(5_000);
    }
}
