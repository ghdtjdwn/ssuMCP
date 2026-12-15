package com.ssuai.domain.library.timeseries;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.ssuai.domain.library.auth.LibraryCredentialLoginService;
import com.ssuai.domain.library.auth.LibraryPasswordEncryptor;
import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.global.exception.LibraryAuthRequiredException;

/**
 * Maintains the sampler-owned Pyxis session, isolated from user/MCP sessions.
 */
@Component
public class LibrarySamplerSessionManager {

    public static final String INTERNAL_SESSION_KEY = "internal:seat-sampler";

    private static final Logger log = LoggerFactory.getLogger(LibrarySamplerSessionManager.class);

    // Repeated refused logins could lock the service account, and each attempt can block for 20 s.
    // Short: the login service reports a timeout the same way as a refusal, and public seat lookups
    // fail while this lasts.
    private static final Duration LOGIN_RETRY_COOLDOWN = Duration.ofSeconds(30);

    private final AtomicBoolean credentialsWarningLogged = new AtomicBoolean();
    private final ReentrantLock loginLock = new ReentrantLock();
    private final AtomicLong finishedLogins = new AtomicLong();
    private Long failedAtNanos;
    private final LibrarySessionStore sessionStore;
    private final LibraryCredentialLoginService credentialLoginService;
    private final LibraryPasswordEncryptor passwordEncryptor;
    private final LibrarySamplerSessionProperties properties;

    public LibrarySamplerSessionManager(
            LibrarySessionStore sessionStore,
            LibraryCredentialLoginService credentialLoginService,
            LibraryPasswordEncryptor passwordEncryptor,
            LibrarySamplerSessionProperties properties) {
        this.sessionStore = sessionStore;
        this.credentialLoginService = credentialLoginService;
        this.passwordEncryptor = passwordEncryptor;
        this.properties = properties;
    }

    public boolean hasCredentials() {
        return properties.hasCredentials();
    }

    public Optional<String> currentToken() {
        return sessionStore.token(INTERNAL_SESSION_KEY);
    }

    public void invalidateToken() {
        sessionStore.invalidate(INTERNAL_SESSION_KEY);
    }

    public Optional<String> loginForRun() {
        if (!hasCredentials()) {
            // Called per public seat-status request too, so warn once only.
            if (credentialsWarningLogged.compareAndSet(false, true)) {
                log.warn("library seat sampler login skipped: service credentials are not configured");
            } else {
                log.debug("library seat sampler login skipped: service credentials are not configured");
            }
            return Optional.empty();
        }
        long seenLogins = finishedLogins.get();
        loginLock.lock();
        try {
            if (finishedLogins.get() != seenLogins) {
                // Another caller logged in while this one waited; reuse its result instead of logging in again.
                return currentToken();
            }
            if (failedAtNanos != null && System.nanoTime() - failedAtNanos < LOGIN_RETRY_COOLDOWN.toNanos()) {
                log.debug("library seat sampler login skipped: cooling down after a failed login");
                return Optional.empty();
            }
            Optional<String> token = login();
            finishedLogins.incrementAndGet();
            return token;
        } finally {
            loginLock.unlock();
        }
    }

    private Optional<String> login() {
        try {
            String encryptedPassword = passwordEncryptor.encrypt(properties.getPassword());
            credentialLoginService.login(INTERNAL_SESSION_KEY, properties.getLoginId(), encryptedPassword);
            // Only a login that threw starts the cool-down: another caller may have invalidated the
            // new token already, which is not a failed login.
            failedAtNanos = null;
            return currentToken();
        } catch (LibraryAuthRequiredException exception) {
            log.warn("library seat sampler login rejected: sessionKey={}",
                    LibrarySessionStore.fingerprint(INTERNAL_SESSION_KEY));
            failedAtNanos = System.nanoTime();
            return Optional.empty();
        } catch (RuntimeException exception) {
            log.warn("library seat sampler login failed: sessionKey={}",
                    LibrarySessionStore.fingerprint(INTERNAL_SESSION_KEY), exception);
            failedAtNanos = System.nanoTime();
            return Optional.empty();
        }
    }
}
