package com.ssuai.domain.library.timeseries;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.ssuai.domain.library.auth.LibraryCredentialLoginService;
import com.ssuai.domain.library.auth.LibraryPasswordEncryptor;
import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.global.exception.LibraryAuthRequiredException;

class LibrarySamplerSessionManagerTests {

    @Test
    void loginForRunEncryptsRawPasswordAndStoresUnderInternalSessionKey() {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionProperties properties = new LibrarySamplerSessionProperties();
        properties.setLoginId("20231234");
        properties.setPassword("sample-password");
        LibrarySamplerSessionManager manager = new LibrarySamplerSessionManager(
                sessionStore,
                credentialLoginService,
                new LibraryPasswordEncryptor(),
                properties);
        when(sessionStore.token(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY))
                .thenReturn(Optional.of("stored-token"));

        Optional<String> token = manager.loginForRun();

        assertThat(token).contains("stored-token");
        ArgumentCaptor<String> encryptedPassword = ArgumentCaptor.forClass(String.class);
        verify(credentialLoginService).login(
                eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY),
                eq("20231234"),
                encryptedPassword.capture());
        assertThat(encryptedPassword.getValue())
                .isEqualTo("NzdCn82E4c0LU+lR4E7qVQ==")
                .doesNotContain("sample-password");
    }

    @Test
    void missingCredentialsIsNoOp() {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionManager manager = new LibrarySamplerSessionManager(
                sessionStore,
                credentialLoginService,
                new LibraryPasswordEncryptor(),
                new LibrarySamplerSessionProperties());

        assertThat(manager.hasCredentials()).isFalse();
        assertThat(manager.loginForRun()).isEmpty();
        verifyNoInteractions(credentialLoginService);
    }

    @Test
    void missingCredentialsWarnsOnlyOnceAcrossLogins() {
        LibrarySamplerSessionManager manager = new LibrarySamplerSessionManager(
                mock(LibrarySessionStore.class),
                mock(LibraryCredentialLoginService.class),
                new LibraryPasswordEncryptor(),
                new LibrarySamplerSessionProperties());
        Logger logger = (Logger) LoggerFactory.getLogger(LibrarySamplerSessionManager.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            manager.loginForRun();
            manager.loginForRun();
        } finally {
            logger.detachAppender(appender);
        }

        assertThat(appender.list.stream().filter(event -> event.getLevel() == Level.WARN).count()).isEqualTo(1);
    }

    @Test
    void concurrentCallersShareOneLogin() throws Exception {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionManager manager = managerWithCredentials(sessionStore, credentialLoginService);
        when(sessionStore.token(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY))
                .thenReturn(Optional.of("stored-token"));
        CountDownLatch loginStarted = new CountDownLatch(1);
        CountDownLatch releaseLogin = new CountDownLatch(1);
        doAnswer(invocation -> {
            loginStarted.countDown();
            releaseLogin.await(5, TimeUnit.SECONDS);
            return null;
        }).when(credentialLoginService).login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Optional<String>> first = executor.submit(manager::loginForRun);
            assertThat(loginStarted.await(5, TimeUnit.SECONDS)).isTrue();
            AtomicReference<Thread> secondThread = new AtomicReference<>();
            Future<Optional<String>> second = executor.submit(() -> {
                secondThread.set(Thread.currentThread());
                return manager.loginForRun();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (secondThread.get() == null || secondThread.get().getState() != Thread.State.WAITING) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.onSpinWait();
            }
            releaseLogin.countDown();

            assertThat(first.get(5, TimeUnit.SECONDS)).contains("stored-token");
            assertThat(second.get(5, TimeUnit.SECONDS)).contains("stored-token");
        } finally {
            executor.shutdownNow();
        }
        verify(credentialLoginService, times(1))
                .login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());
    }

    @Test
    void refusedLoginIsNotRetriedDuringCooldown() {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionManager manager = managerWithCredentials(sessionStore, credentialLoginService);
        doThrow(new LibraryAuthRequiredException()).when(credentialLoginService)
                .login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());

        assertThat(manager.loginForRun()).isEmpty();
        assertThat(manager.loginForRun()).isEmpty();

        verify(credentialLoginService, times(1))
                .login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());
    }

    @Test
    void successfulLoginLeavesNoCooldownForTheNextLogin() {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionManager manager = managerWithCredentials(sessionStore, credentialLoginService);
        when(sessionStore.token(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY))
                .thenReturn(Optional.of("first-token"), Optional.of("second-token"));

        assertThat(manager.loginForRun()).contains("first-token");
        manager.invalidateToken();
        assertThat(manager.loginForRun()).contains("second-token");

        verify(credentialLoginService, times(2))
                .login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());
    }

    @Test
    void tokenInvalidatedRightAfterLoginDoesNotStartTheCooldown() {
        LibrarySessionStore sessionStore = mock(LibrarySessionStore.class);
        LibraryCredentialLoginService credentialLoginService = mock(LibraryCredentialLoginService.class);
        LibrarySamplerSessionManager manager = managerWithCredentials(sessionStore, credentialLoginService);
        when(sessionStore.token(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY))
                .thenReturn(Optional.empty(), Optional.of("second-token"));

        assertThat(manager.loginForRun()).isEmpty();  // another caller invalidated the new token
        assertThat(manager.loginForRun()).contains("second-token");

        verify(credentialLoginService, times(2))
                .login(eq(LibrarySamplerSessionManager.INTERNAL_SESSION_KEY), anyString(), anyString());
    }

    private static LibrarySamplerSessionManager managerWithCredentials(
            LibrarySessionStore sessionStore, LibraryCredentialLoginService credentialLoginService) {
        LibrarySamplerSessionProperties properties = new LibrarySamplerSessionProperties();
        properties.setLoginId("20231234");
        properties.setPassword("sample-password");
        return new LibrarySamplerSessionManager(
                sessionStore, credentialLoginService, new LibraryPasswordEncryptor(), properties);
    }
}
