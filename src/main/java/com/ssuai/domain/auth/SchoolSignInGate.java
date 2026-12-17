package com.ssuai.domain.auth;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.ssuai.global.exception.ConnectorRateLimitedException;

/**
 * Bounds the SmartID-token sign-ins at the school (u-SAINT, LMS) running at once, all users
 * together. Anyone can call the sign-in callbacks with made-up tokens; each call is a sign-in from
 * our one outbound address that holds a request thread (rusaint waits up to about 90 seconds).
 * A real web sign-in takes about 2.2 to 3.5 seconds, so 16 places pass roughly 5 to 7 sign-ins a
 * second, above what a promotion burst of real students needs. Past the bound a sign-in waits up
 * to 10 seconds for a place, then is refused with the "try again later" page.
 */
@Component
public class SchoolSignInGate {

    private final Semaphore places;
    private final Duration wait;

    public SchoolSignInGate(
            @Value("${ssuai.auth.sign-in-max-concurrent:16}") int maxConcurrent,
            @Value("${ssuai.auth.sign-in-wait:10s}") Duration wait) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("ssuai.auth.sign-in-max-concurrent must be >= 1");
        }
        this.places = new Semaphore(maxConcurrent);
        this.wait = wait;
    }

    /** Runs one sign-in, or throws {@link ConnectorRateLimitedException} when no place frees up in time. */
    public <T> T run(Supplier<T> signIn) {
        try {
            if (!places.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new ConnectorRateLimitedException(wait, null);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ConnectorRateLimitedException(wait, exception);
        }
        try {
            return signIn.get();
        } finally {
            places.release();
        }
    }
}
