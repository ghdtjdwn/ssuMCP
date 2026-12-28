package com.ssuai.domain.library.reservation.intent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.domain.auth.mcp.McpAuthService;
import com.ssuai.domain.auth.mcp.McpProviderCredentialRevokedException;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.library.events.LibrarySeatEventPublisher;
import com.ssuai.domain.library.redis.LibraryDistributedLockClient;
import com.ssuai.domain.library.redis.LibraryRedisMetrics;
import com.ssuai.domain.library.redis.LibraryRedisProperties;
import com.ssuai.domain.library.reservation.LibraryReservationConnector;
import com.ssuai.domain.library.reservation.LibraryReservationRequest;
import com.ssuai.domain.library.reservation.LibraryReservationResult;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;

class LibraryReservationWorkerTests {

    private static final Instant NOW = Instant.parse("2026-06-11T00:00:00Z");
    private static final long SEAT_ID = 3179L;
    private static final int ROOM_ID = 57;
    private static final String TOKEN = "pyxis-token";

    private LibraryReservationIntentTransactions transactions;
    private LibraryReservationSeatSelector seatSelector;
    private LibrarySessionStore sessionStore;
    private LibraryReservationConnector connector;
    private LibrarySeatEventPublisher seatEventPublisher;
    private LibraryReservationWorker worker;

    @BeforeEach
    void setUp() {
        transactions = mock(LibraryReservationIntentTransactions.class);
        seatSelector = mock(LibraryReservationSeatSelector.class);
        sessionStore = mock(LibrarySessionStore.class);
        connector = mock(LibraryReservationConnector.class);
        seatEventPublisher = mock(LibrarySeatEventPublisher.class);
        worker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                LibraryDistributedLockClient.noop(),
                new LibraryRedisMetrics(new SimpleMeterRegistry()),
                new LibraryRedisProperties());

        when(transactions.claimExpiredLeases()).thenReturn(List.of());
        when(seatSelector.selectionForTargetSeat(eq(SEAT_ID), any())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(
                any(LibraryReservationIntent.class),
                any(LibraryReservationSeatSelection.class),
                any(),
                anySet()))
                .thenAnswer(invocation -> Optional.of(invocation.getArgument(1)));
    }

    @Test
    void sameSeatGroupCallsReserveOnceAndKeepsOtherWaitsWaiting() {
        LibraryReservationIntent first = claimedIntent(1L, "session-1");
        LibraryReservationIntent second = claimedIntent(2L, "session-2");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(first, second));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(sessionStore.token("session-2")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(first), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findAvailableSeat(eq(second), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        worker.poll();

        verify(connector).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(transactions).returnToWaiting(2L,
                "Another local wait intent already attempted this seat in the same worker tick."
                        + " Waiting for another seat.");
        verify(transactions, never()).failRace(eq(2L), any(), any());
        verify(transactions).succeed(eq(1L), eq(SEAT_ID), any());
        verify(seatEventPublisher).reserve(null, SEAT_ID);
        verify(sessionStore).recordSuccess("session-1");
        verify(sessionStore, never()).recordSuccess("session-2");
    }

    @Test
    void revokedMcpOwnerIsRejectedBeforeTokenReadOrReservation() {
        McpAuthService authService = mock(McpAuthService.class);
        LibraryReservationWorker securedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                LibraryDistributedLockClient.noop(),
                new LibraryRedisMetrics(new SimpleMeterRegistry()),
                new LibraryRedisProperties(),
                authService);
        LibraryReservationIntent intent = LibraryReservationIntent.requestedForMcp(
                "owner-session", "credential-generation", null, null, null, SEAT_ID,
                NOW, NOW.plus(Duration.ofHours(1)));
        intent.markWaitingForSeat(NOW);
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", 99L);
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(authService.ownsProviderCredential(
                "owner-session", com.ssuai.domain.auth.mcp.McpProviderType.LIBRARY,
                "credential-generation")).thenReturn(false);

        securedWorker.wake();

        verify(transactions).failAuth(99L, "MCP provider generation was revoked.");
        verify(sessionStore, never()).token(any());
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void currentMcpOwnerReservesOnlyInsideCredentialFence() {
        McpAuthService authService = mock(McpAuthService.class);
        LibraryReservationWorker securedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                LibraryDistributedLockClient.noop(),
                new LibraryRedisMetrics(new SimpleMeterRegistry()),
                new LibraryRedisProperties(),
                authService);
        LibraryReservationIntent intent = LibraryReservationIntent.immediateReservationForMcp(
                "owner-session", "credential-generation", SEAT_ID, 77L,
                NOW, NOW.plus(Duration.ofHours(1)));
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", 100L);
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(authService.ownsProviderCredential(
                "owner-session", McpProviderType.LIBRARY, "credential-generation"))
                .thenReturn(true);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(3)).get())
                .when(authService)
                .executeWhileProviderCredentialCurrent(
                        eq("owner-session"), eq(McpProviderType.LIBRARY),
                        eq("credential-generation"), any());
        when(sessionStore.token("credential-generation")).thenReturn(Optional.of(TOKEN));
        when(connector.reserve(TOKEN, new LibraryReservationRequest(SEAT_ID)))
                .thenReturn(new LibraryReservationResult(
                        100L, "room", "74", "09:00", "13:00", ROOM_ID, SEAT_ID));

        securedWorker.wake();

        verify(authService).executeWhileProviderCredentialCurrent(
                eq("owner-session"), eq(McpProviderType.LIBRARY),
                eq("credential-generation"), any());
        verify(connector).reserve(TOKEN, new LibraryReservationRequest(SEAT_ID));
        verify(transactions).succeed(eq(100L), eq(SEAT_ID), any());
    }

    @Test
    void reservationRefusedOutsideReservableHoursIsNotReportedAsTaken() {
        McpAuthService authService = mock(McpAuthService.class);
        LibraryReservationWorker securedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                LibraryDistributedLockClient.noop(),
                new LibraryRedisMetrics(new SimpleMeterRegistry()),
                new LibraryRedisProperties(),
                authService);
        LibraryReservationIntent intent = LibraryReservationIntent.immediateReservationForMcp(
                "owner-session", "credential-generation", SEAT_ID, 77L,
                NOW, NOW.plus(Duration.ofHours(1)));
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", 100L);
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(authService.ownsProviderCredential(
                "owner-session", McpProviderType.LIBRARY, "credential-generation"))
                .thenReturn(true);
        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(3)).get())
                .when(authService)
                .executeWhileProviderCredentialCurrent(
                        eq("owner-session"), eq(McpProviderType.LIBRARY),
                        eq("credential-generation"), any());
        when(sessionStore.token("credential-generation")).thenReturn(Optional.of(TOKEN));
        when(connector.reserve(TOKEN, new LibraryReservationRequest(SEAT_ID)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.seat.notAvailablePeriod"));

        securedWorker.wake();

        verify(transactions).failRace(eq(100L), eq(SEAT_ID), contains("reservable hours"));
    }

    @Test
    void broadWaitRefusedOutsideReservableHoursKeepsWaitingForAnotherSeat() {
        LibraryReservationIntent intent = claimedBroadIntent(22L, "session-22");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-22")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(TOKEN, new LibraryReservationRequest(SEAT_ID)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.seat.notAvailablePeriod"));

        worker.poll();

        verify(transactions).returnToWaiting(eq(22L), contains("reservable hours"));
        verify(transactions, never()).failRace(eq(22L), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "warning.seat.occupied", "warning.seat.notAvailablePeriod", "warning.seat.someAccountRestriction"})
    @SuppressWarnings("unchecked")
    void aDayLongWaitAgainstAConstantlyRefusingLibraryPostsAtMostThreeTimes(String code) {
        LibraryReservationIntent intent = claimedBroadIntent(30L, "session-30");
        AtomicBoolean ended = new AtomicBoolean();
        when(transactions.claimWaitingBatch()).thenAnswer(call -> ended.get() ? List.of() : List.of(intent));
        doAnswer(call -> {
            ended.set(true);
            return null;
        }).when(transactions).failUpstream(eq(30L), any());
        when(sessionStore.token("session-30")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        // The selector honours the rooms the worker excludes for this wait.
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenAnswer(call ->
                ((java.util.Set<Integer>) call.getArgument(1)).contains(ROOM_ID)
                        ? Optional.empty()
                        : Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenThrow(new LibrarySeatNotAvailableException(code));

        // At the real backoff (30 s doubling to 5 min) a 1440-minute wait gets about 290 attempts.
        for (int tick = 0; tick < 300; tick++) {
            worker.poll();
        }

        verify(connector, atMost(3)).reserve(eq(TOKEN), any(LibraryReservationRequest.class));
        verify(transactions, never()).failRace(eq(30L), any(), any());
    }

    @Test
    void finalCredentialFenceDenialPreventsReserveAfterEarlierChecksPassed() {
        McpAuthService authService = mock(McpAuthService.class);
        LibraryReservationWorker securedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                LibraryDistributedLockClient.noop(),
                new LibraryRedisMetrics(new SimpleMeterRegistry()),
                new LibraryRedisProperties(),
                authService);
        LibraryReservationIntent intent = LibraryReservationIntent.immediateReservationForMcp(
                "owner-session", "credential-generation", SEAT_ID, 78L,
                NOW, NOW.plus(Duration.ofHours(1)));
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", 101L);
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(authService.ownsProviderCredential(
                "owner-session", McpProviderType.LIBRARY, "credential-generation"))
                .thenReturn(true);
        when(sessionStore.token("credential-generation")).thenReturn(Optional.of(TOKEN));
        org.mockito.Mockito.doThrow(new McpProviderCredentialRevokedException())
                .when(authService)
                .executeWhileProviderCredentialCurrent(
                        eq("owner-session"), eq(McpProviderType.LIBRARY),
                        eq("credential-generation"), any());

        securedWorker.wake();

        verify(transactions).failAuth(101L, "MCP provider generation was revoked.");
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void wakeUsesTheSameWorkerPathAsScheduledPoll() {
        when(transactions.claimWaitingBatch()).thenReturn(List.of());

        worker.wake();

        verify(transactions).expireWaiting();
        verify(transactions).claimExpiredLeases();
        verify(transactions).claimWaitingBatch();
    }

    @Test
    void missingSessionTokenFailsAuthBeforeSeatScan() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.empty());

        worker.poll();

        verify(transactions).failAuth(1L, "Library session token is missing or expired.");
        verify(seatSelector, never()).findAvailableSeat(eq(intent), anySet());
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void noMatchingSeatReturnsIntentToWaiting() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.empty());

        worker.poll();

        verify(transactions).returnToWaiting(1L);
        verify(connector, never()).reserve(any(), any());
    }

    static Stream<RuntimeException> transientReadFailures() {
        return Stream.of(
                new ConnectorTimeoutException(),
                new ConnectorUnavailableException(),
                new ConnectorRateLimitedException(Duration.ofSeconds(1), null),
                CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("pyxis-read")),
                RequestNotPermitted.createRequestNotPermitted(RateLimiter.ofDefaults("pyxis-read")),
                BulkheadFullException.createBulkheadFullException(Bulkhead.ofDefaults("pyxis")));
    }

    @ParameterizedTest
    @MethodSource("transientReadFailures")
    void transientSeatListFailureKeepsTheWaitAndTheNextPollPicksItUp(RuntimeException failure) {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet()))
                .thenThrow(failure)
                .thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        worker.poll();

        verify(transactions).returnToWaiting(eq(1L), contains("could not be read"));
        verify(transactions, never()).failUpstream(any(), any());
        verify(connector, never()).reserve(any(), any());

        worker.poll();

        verify(connector).reserve(TOKEN, new LibraryReservationRequest(SEAT_ID));
        verify(transactions).succeed(eq(1L), eq(SEAT_ID), any());
    }

    @Test
    void transientFreshSeatReadFailureKeepsTheWaitWithoutReserve() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(eq(intent), any(), any(), anySet()))
                .thenThrow(new ConnectorUnavailableException());

        worker.poll();

        verify(transactions).returnToWaiting(eq(1L), contains("could not be read"));
        verify(transactions, never()).failUpstream(any(), any());
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void unexpectedSeatListFailureStillEndsTheWait() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenThrow(new IllegalStateException("bug"));

        worker.poll();

        verify(transactions).failUpstream(1L, "Unable to read current library seat availability.");
        verify(transactions, never()).returnToWaiting(eq(1L), any());
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void reservationWriteFailureStillEndsTheWaitWithoutRetry() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenThrow(new ConnectorUnavailableException());

        worker.poll();

        verify(connector, times(1)).reserve(any(), any());
        verify(transactions).failUpstream(1L, "Library reservation upstream failed.");
        verify(transactions, never()).returnToWaiting(eq(1L), any());
        verify(transactions, never()).returnToWaiting(1L);
    }

    @Test
    void existingChargeSatisfiesNonImmediateWaitWithoutSeatScanOrReserve() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        LibraryReservationResult current =
                new LibraryReservationResult(101L, "room", "91", "10:00", "14:00", 58, 9001L);
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.of(current));

        worker.poll();

        verify(transactions).succeed(
                1L,
                9001L,
                "User already holds a library seat; skipping auto-reserve to avoid double-booking. "
                        + "room 91 reserved, chargeId=101, time=10:00~14:00");
        verify(seatSelector, never()).findAvailableSeat(eq(intent), anySet());
        verify(connector, never()).reserve(any(), any());
    }

    @Test
    void emptyCurrentChargeContinuesNonImmediateWaitReservation() {
        LibraryReservationIntent intent = claimedIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        worker.poll();

        verify(connector).getCurrentCharge(TOKEN);
        verify(seatSelector).findAvailableSeat(eq(intent), anySet());
        verify(connector).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(transactions).succeed(eq(1L), eq(SEAT_ID), any());
    }

    @Test
    void staleCacheSecondSameSeatWaitKeepsWaitingWithoutDoomedReserve() {
        LibraryReservationIntent first = claimedIntent(1L, "session-1");
        LibraryReservationIntent second = claimedIntent(2L, "session-2");
        when(transactions.claimWaitingBatch())
                .thenReturn(List.of(first))
                .thenReturn(List.of(second));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(sessionStore.token("session-2")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(first), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findAvailableSeat(eq(second), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(eq(first), eq(selection(SEAT_ID)), eq(TOKEN), anySet()))
                .thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(eq(second), eq(selection(SEAT_ID)), eq(TOKEN), anySet()))
                .thenReturn(Optional.empty());
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        worker.poll();
        worker.poll();

        verify(connector, times(1)).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(transactions).succeed(eq(1L), eq(SEAT_ID), any());
        // A registered wait goes on looking for another seat instead of ending as "taken".
        verify(transactions).returnToWaiting(2L, "Seat was already taken upstream. Waiting for another seat.");
        verify(transactions, never()).failRace(eq(2L), any(), any());
    }

    @Test
    void freshReadRetargetsBroadWaitBeforeReservation() {
        long replacementSeatId = 3180L;
        LibraryReservationIntent intent = claimedBroadIntent(20L, "session-20");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-20")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(eq(intent), eq(selection(SEAT_ID)), eq(TOKEN), anySet()))
                .thenReturn(Optional.of(selection(replacementSeatId)));
        when(seatSelector.findFreshAvailableSeat(eq(intent), eq(selection(replacementSeatId)), eq(TOKEN), anySet()))
                .thenReturn(Optional.of(selection(replacementSeatId)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "75", "09:00", "13:00",
                        ROOM_ID, replacementSeatId));

        worker.poll();

        verify(connector, never()).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(connector).reserve(eq(TOKEN), eq(new LibraryReservationRequest(replacementSeatId)));
        verify(transactions).succeed(eq(20L), eq(replacementSeatId), any());
    }

    @Test
    void freshReadReselectionExhaustionKeepsTheWaitWithoutReserve() {
        LibraryReservationIntent intent = claimedBroadIntent(21L, "session-21");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-21")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(
                eq(intent),
                any(LibraryReservationSeatSelection.class),
                eq(TOKEN),
                anySet()))
                .thenReturn(Optional.of(selection(3180L)))
                .thenReturn(Optional.of(selection(3181L)))
                .thenReturn(Optional.of(selection(3182L)));

        worker.poll();

        verify(connector, never()).reserve(any(), any());
        verify(seatSelector, times(3)).findFreshAvailableSeat(
                eq(intent),
                any(LibraryReservationSeatSelection.class),
                eq(TOKEN),
                anySet());
        verify(transactions).returnToWaiting(
                21L,
                "Fresh library seat availability changed too many times before reservation."
                        + " Waiting for another seat.");
    }

    @Test
    void immediateReservationSkipsSeatScanAndUsesTargetSeat() {
        LibraryReservationIntent intent = claimedImmediateIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN))
                .thenReturn(Optional.of(new LibraryReservationResult(
                        101L, "other room", "91", "10:00", "14:00", 58, 9001L)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        worker.poll();

        verify(connector, never()).getCurrentCharge(any());
        verify(seatSelector, never()).findAvailableSeat(eq(intent), anySet());
        verify(connector).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(transactions).succeed(eq(1L), eq(SEAT_ID), any());
    }

    @Test
    void reserveSuccessPublishesSeatEventWithResultRoomAndSeat() {
        LibraryReservationIntent intent = claimedImmediateIntent(1L, "session-1");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00", 58, 3179L));

        worker.poll();

        verify(seatEventPublisher).reserve(58, 3179L);
    }

    @Test
    void recentImmediateSeatAttemptFailsLaterClaimedGroupLocally() {
        LibraryReservationIntent first = claimedImmediateIntent(1L, "session-1");
        LibraryReservationIntent second = claimedImmediateIntent(2L, "session-2");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(first, second));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(sessionStore.token("session-2")).thenReturn(Optional.of(TOKEN));
        when(transactions.hasActiveCompletedImmediateAttemptForSeat(SEAT_ID)).thenReturn(true);

        worker.poll();

        verify(connector, never()).reserve(any(), any());
        verify(transactions).failSuppressed(
                1L, SEAT_ID, "Another recent immediate reservation intent already resolved this seat.");
        verify(transactions).failSuppressed(
                2L, SEAT_ID, "Another recent immediate reservation intent already resolved this seat.");
    }

    @Test
    void recentImmediateSeatAttemptDoesNotStopAWaitInTheSameGroup() {
        LibraryReservationIntent immediate = claimedImmediateIntent(1L, "session-1");
        LibraryReservationIntent wait = claimedIntent(2L, "session-2");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(immediate, wait));
        when(sessionStore.token("session-1")).thenReturn(Optional.of(TOKEN));
        when(sessionStore.token("session-2")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        when(seatSelector.findAvailableSeat(eq(wait), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(seatSelector.findFreshAvailableSeat(eq(wait), eq(selection(SEAT_ID)), eq(TOKEN), anySet()))
                .thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));
        when(transactions.hasActiveCompletedImmediateAttemptForSeat(SEAT_ID)).thenReturn(true);

        worker.poll();

        verify(transactions).failSuppressed(
                1L, SEAT_ID, "Another recent immediate reservation intent already resolved this seat.");
        verify(transactions).succeed(eq(2L), eq(SEAT_ID), any());
        verify(connector, times(1)).reserve(any(), any());
    }

    @Test
    void reaperVerifiesCurrentChargeForExpiredLease() {
        LibraryReservationIntent intent = claimedIntent(7L, "session-7");
        when(transactions.claimWaitingBatch()).thenReturn(List.of());
        when(transactions.claimExpiredLeases()).thenReturn(List.of(intent));
        when(sessionStore.token("session-7")).thenReturn(Optional.of(TOKEN));
        when(connector.getCurrentCharge(TOKEN))
                .thenReturn(Optional.of(new LibraryReservationResult(101L, "room", "91", "10:00", "14:00")));

        worker.poll();

        verify(connector).getCurrentCharge(TOKEN);
        verify(transactions).succeed(eq(7L), eq(SEAT_ID), any());
    }

    @Test
    void seatLockAcquiredExecutesReservation() {
        FakeLockClient lockClient = FakeLockClient.acquired();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LibraryReservationWorker lockedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                lockClient, new LibraryRedisMetrics(meterRegistry), new LibraryRedisProperties());
        LibraryReservationIntent intent = claimedIntent(10L, "session-10");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-10")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));
        when(connector.reserve(eq(TOKEN), any(LibraryReservationRequest.class)))
                .thenReturn(new LibraryReservationResult(100L, "room", "74", "09:00", "13:00"));

        lockedWorker.poll();

        verify(connector).reserve(eq(TOKEN), eq(new LibraryReservationRequest(SEAT_ID)));
        verify(transactions).succeed(eq(10L), eq(SEAT_ID), any());
        assertThat(lockClient.releases.get()).isEqualTo(1);
        assertThat(meterRegistry.find("library.seat.lock")
                .tag("outcome", "acquired").counter().count()).isEqualTo(1.0);
    }

    @Test
    void seatLockContentionDefersForRetryWithoutCallingPyxis() {
        // Fail-closed: "couldn't acquire within the wait window" must NOT terminally
        // fail the intent; it is deferred to the worker's existing retry path (returnToWaiting),
        // never a lock-less reservation.
        FakeLockClient lockClient = FakeLockClient.skipped();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LibraryReservationWorker lockedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                lockClient, new LibraryRedisMetrics(meterRegistry), new LibraryRedisProperties());
        LibraryReservationIntent intent = claimedIntent(11L, "session-11");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-11")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));

        lockedWorker.poll();

        verify(connector, never()).reserve(any(), any());
        verify(transactions).returnToWaiting(11L);
        verify(transactions, never()).failRace(eq(11L), any(), any());
        assertThat(meterRegistry.find("library.seat.lock")
                .tag("outcome", "skipped").counter().count()).isEqualTo(1.0);
    }

    @Test
    void seatLockRedisFailureFailsClosedAndDefersForRetry() {
        // Fail-closed: a Redis/lock exception must NEVER reserve without the lock
        // (double-booking risk). The intent is deferred via returnToWaiting, and reserve upstream
        // is never called.
        FakeLockClient lockClient = FakeLockClient.failing();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LibraryReservationWorker lockedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                lockClient, new LibraryRedisMetrics(meterRegistry), new LibraryRedisProperties());
        LibraryReservationIntent intent = claimedIntent(12L, "session-12");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-12")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));

        lockedWorker.poll();

        verify(connector, never()).reserve(any(), any());
        verify(transactions).returnToWaiting(12L);
        verify(transactions, never()).succeed(eq(12L), any(), any());
        assertThat(meterRegistry.find("library.seat.lock")
                .tag("outcome", "deferred").counter().count()).isEqualTo(1.0);
    }

    @Test
    void seatLockInterruptFailsClosedAndDefersForRetry() {
        // Fail-closed: an interrupt while acquiring the lock must NOT reserve
        // lock-less; defer for retry instead.
        FakeLockClient lockClient = FakeLockClient.interrupting();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        LibraryReservationWorker lockedWorker = new LibraryReservationWorker(
                transactions, seatSelector, sessionStore, connector, seatEventPublisher,
                lockClient, new LibraryRedisMetrics(meterRegistry), new LibraryRedisProperties());
        LibraryReservationIntent intent = claimedIntent(13L, "session-13");
        when(transactions.claimWaitingBatch()).thenReturn(List.of(intent));
        when(sessionStore.token("session-13")).thenReturn(Optional.of(TOKEN));
        when(seatSelector.findAvailableSeat(eq(intent), anySet())).thenReturn(Optional.of(selection(SEAT_ID)));

        lockedWorker.poll();

        verify(connector, never()).reserve(any(), any());
        verify(transactions).returnToWaiting(13L);
        assertThat(meterRegistry.find("library.seat.lock")
                .tag("outcome", "deferred").counter().count()).isEqualTo(1.0);
        assertThat(Thread.interrupted()).isTrue(); // interrupt flag re-raised then cleared here
    }

    private static final class FakeLockClient implements LibraryDistributedLockClient {
        private final String mode;
        final AtomicInteger releases = new AtomicInteger();

        private FakeLockClient(String mode) { this.mode = mode; }

        static FakeLockClient acquired() { return new FakeLockClient("acquired"); }
        static FakeLockClient skipped() { return new FakeLockClient("skipped"); }
        static FakeLockClient failing() { return new FakeLockClient("failing"); }
        static FakeLockClient interrupting() { return new FakeLockClient("interrupting"); }

        @Override
        public Optional<LockLease> tryAcquire(String lockName, Duration waitTime) throws InterruptedException {
            return switch (mode) {
                case "acquired" -> Optional.of(releases::incrementAndGet);
                case "skipped" -> Optional.empty();
                case "failing" -> throw new IllegalStateException("redis down");
                case "interrupting" -> throw new InterruptedException("lock wait interrupted");
                default -> throw new IllegalStateException("unknown mode: " + mode);
            };
        }
    }

    private static LibraryReservationIntent claimedIntent(long id, String sessionKey) {
        LibraryReservationIntent intent = LibraryReservationIntent.requested(
                sessionKey,
                sessionKey,
                null,
                null,
                null,
                SEAT_ID,
                NOW,
                NOW.plus(Duration.ofHours(2)));
        intent.markWaitingForSeat(NOW);
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", id);
        return intent;
    }

    private static LibraryReservationIntent claimedBroadIntent(long id, String sessionKey) {
        LibraryReservationIntent intent = LibraryReservationIntent.requested(
                sessionKey,
                sessionKey,
                null,
                null,
                null,
                null,
                NOW,
                NOW.plus(Duration.ofHours(2)));
        intent.markWaitingForSeat(NOW);
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", id);
        return intent;
    }

    private static LibraryReservationIntent claimedImmediateIntent(long id, String sessionKey) {
        LibraryReservationIntent intent = LibraryReservationIntent.immediateReservation(
                sessionKey,
                sessionKey,
                SEAT_ID,
                77L,
                NOW,
                NOW.plus(Duration.ofMinutes(5)));
        intent.claimForReservation(NOW, Duration.ofSeconds(30));
        ReflectionTestUtils.setField(intent, "id", id);
        return intent;
    }

    private static LibraryReservationSeatSelection selection(long seatId) {
        return new LibraryReservationSeatSelection(seatId, ROOM_ID);
    }
}
