package com.ssuai.domain.library.reservation.intent;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpAuthService;
import com.ssuai.domain.auth.mcp.McpProviderCredentialRevokedException;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.library.events.LibrarySeatEventPublisher;
import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.domain.library.redis.LibraryDistributedLockClient;
import com.ssuai.domain.library.redis.LibraryRedisMetrics;
import com.ssuai.domain.library.redis.LibraryRedisProperties;
import com.ssuai.domain.library.reservation.LibraryReservationConnector;
import com.ssuai.domain.library.reservation.LibraryReservationRequest;
import com.ssuai.domain.library.reservation.LibraryReservationResult;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibraryAuthRequiredException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;

@Component
public class LibraryReservationWorker {

    private static final Logger log = LoggerFactory.getLogger(LibraryReservationWorker.class);
    private static final int MAX_FRESH_RESELECTIONS = 2;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    // Bounds on how often one wait may be refused by the library (ADR 0108): a refusal other
    // than "seat taken" twice in a row, or any three refusals, ends the wait.
    private static final int MAX_SAME_REFUSALS_IN_A_ROW = 2;
    private static final int MAX_REFUSALS = 3;

    private final LibraryReservationIntentTransactions transactions;
    private final LibraryReservationSeatSelector seatSelector;
    private final LibrarySessionStore sessionStore;
    private final LibraryReservationConnector reservationConnector;
    private final LibrarySeatEventPublisher seatEventPublisher;
    private final LibraryDistributedLockClient lockClient;
    private final LibraryRedisMetrics redisMetrics;
    private final LibraryRedisProperties redisProperties;
    private final McpAuthService mcpAuthService;
    private final AtomicBoolean polling = new AtomicBoolean(false);
    // In-process memory of library refusals per wait. A restart forgets it, which costs at most
    // the bounds above once more.
    private final Map<Long, Refusals> refusals = new ConcurrentHashMap<>();

    @Autowired
    public LibraryReservationWorker(
            LibraryReservationIntentTransactions transactions,
            LibraryReservationSeatSelector seatSelector,
            LibrarySessionStore sessionStore,
            LibraryReservationConnector reservationConnector,
            LibrarySeatEventPublisher seatEventPublisher,
            LibraryDistributedLockClient lockClient,
            LibraryRedisMetrics redisMetrics,
            LibraryRedisProperties redisProperties,
            McpAuthService mcpAuthService) {
        this.transactions = transactions;
        this.seatSelector = seatSelector;
        this.sessionStore = sessionStore;
        this.reservationConnector = reservationConnector;
        this.seatEventPublisher = seatEventPublisher;
        this.lockClient = lockClient;
        this.redisMetrics = redisMetrics;
        this.redisProperties = redisProperties;
        this.mcpAuthService = mcpAuthService;
    }

    LibraryReservationWorker(
            LibraryReservationIntentTransactions transactions,
            LibraryReservationSeatSelector seatSelector,
            LibrarySessionStore sessionStore,
            LibraryReservationConnector reservationConnector,
            LibrarySeatEventPublisher seatEventPublisher,
            LibraryDistributedLockClient lockClient,
            LibraryRedisMetrics redisMetrics,
            LibraryRedisProperties redisProperties) {
        this(transactions, seatSelector, sessionStore, reservationConnector,
                seatEventPublisher, lockClient, redisMetrics, redisProperties, null);
    }

    @Scheduled(fixedDelayString = "#{@libraryReservationIntentProperties.pollInterval.toMillis()}")
    public void poll() {
        runOnce();
    }

    public void wake() {
        runOnce();
    }

    private void runOnce() {
        if (!polling.compareAndSet(false, true)) {
            return;
        }
        try {
            pollInternal();
        } finally {
            polling.set(false);
        }
    }

    private void pollInternal() {
        // A wait lives at most a day; older refusal memory belongs to finished intents.
        refusals.values().removeIf(memory -> memory.day().isBefore(today().minusDays(1)));
        transactions.expireWaiting();
        recoverExpiredLeases();

        List<LibraryReservationIntent> claimed = transactions.claimWaitingBatch();
        if (claimed.isEmpty()) {
            return;
        }

        Map<Long, List<ReadyIntent>> bySeat = new LinkedHashMap<>();
        for (LibraryReservationIntent intent : claimed) {
            Optional<ReadyIntent> ready = prepare(intent);
            ready.ifPresent(value -> bySeat.computeIfAbsent(
                    value.selection().seatId(),
                    ignored -> new ArrayList<>()).add(value));
        }
        bySeat.forEach(this::processSeatGroup);
    }

    private Optional<ReadyIntent> prepare(LibraryReservationIntent intent) {
        if (!hasCurrentOwner(intent)) {
            transactions.failAuth(intent.getId(), "MCP provider generation was revoked.");
            return Optional.empty();
        }
        String token = sessionStore.token(intent.getSessionKey()).orElse(null);
        if (token == null) {
            transactions.failAuth(intent.getId(), "Library session token is missing or expired.");
            return Optional.empty();
        }
        try {
            if (intent.isImmediateReservation()) {
                Optional<LibraryReservationSeatSelection> selection =
                        seatSelector.selectionForTargetSeat(intent.getTargetSeatId(), intent.getSessionKey());
                if (selection.isEmpty()) {
                    transactions.failUpstream(
                            intent.getId(),
                            "Unable to resolve library room for target seat before reservation.");
                    return Optional.empty();
                }
                return Optional.of(new ReadyIntent(intent, token, selection.get()));
            }
            Optional<LibraryReservationResult> current;
            try {
                current = reservationConnector.getCurrentCharge(token);
            } catch (LibraryAuthRequiredException exception) {
                transactions.failAuth(intent.getId(), "Library session token is missing or expired.");
                return Optional.empty();
            } catch (RuntimeException exception) {
                log.warn("library reservation intent current charge check failed; proceeding with seat scan: intentId={}",
                        intent.getId(), exception);
                current = Optional.empty();
            }
            if (current.isPresent()) {
                LibraryReservationResult result = current.get();
                Long existingSeatId = result.seatId() == null ? intent.getTargetSeatId() : result.seatId();
                transactions.succeed(
                        intent.getId(),
                        existingSeatId,
                        "User already holds a library seat; skipping auto-reserve to avoid double-booking. "
                                + successMessage(result));
                return Optional.empty();
            }
            Optional<LibraryReservationSeatSelection> selection =
                    seatSelector.findAvailableSeat(intent, closedRoomsToday(intent.getId()));
            if (selection.isEmpty()) {
                transactions.returnToWaiting(intent.getId());
                return Optional.empty();
            }
            return Optional.of(new ReadyIntent(intent, token, selection.get()));
        } catch (LibraryAuthRequiredException exception) {
            transactions.failAuth(intent.getId(), "Library session token is missing or expired.");
            return Optional.empty();
        } catch (RuntimeException exception) {
            if (!intent.isImmediateReservation() && isTransientReadFailure(exception)) {
                keepWaitingAfterReadFailure(intent.getId(), exception);
                return Optional.empty();
            }
            log.warn("library reservation intent seat scan failed: intentId={}", intent.getId(), exception);
            transactions.failUpstream(intent.getId(), "Unable to read current library seat availability.");
            return Optional.empty();
        }
    }

    private void processSeatGroup(Long seatId, List<ReadyIntent> group) {
        List<ReadyIntent> intents = group;
        if (transactions.hasActiveCompletedImmediateAttemptForSeat(seatId)) {
            String reason = "Another recent immediate reservation intent already resolved this seat.";
            // Waits go on: the fresh read under the seat lock skips a taken seat and can pick another one.
            intents = new ArrayList<>();
            for (ReadyIntent intent : group) {
                if (intent.intent().isImmediateReservation()) {
                    transactions.failSuppressed(intent.intentId(), seatId, reason);
                } else {
                    intents.add(intent);
                }
            }
            if (intents.isEmpty()) {
                return;
            }
        }
        ReadyIntent winner = intents.get(0);
        for (int index = 1; index < intents.size(); index++) {
            seatLost(intents.get(index), seatId,
                    "Another local wait intent already attempted this seat in the same worker tick.");
        }
        executeWithSeatLock(winner, winner.selection());
    }

    private void executeWithSeatLock(ReadyIntent intent, LibraryReservationSeatSelection initialSelection) {
        LibraryReservationSeatSelection selection = initialSelection;
        Set<Long> staleSeatIds = new LinkedHashSet<>();
        int reselections = 0;
        while (true) {
            SeatLockAttemptResult result = executeWithSeatLockOnce(intent, selection, staleSeatIds);
            if (result.done()) {
                return;
            }
            if (reselections >= MAX_FRESH_RESELECTIONS) {
                seatLost(intent, selection.seatId(),
                        "Fresh library seat availability changed too many times before reservation.");
                return;
            }
            staleSeatIds.add(selection.seatId());
            selection = result.nextSelection().orElseThrow();
            reselections++;
        }
    }

    private SeatLockAttemptResult executeWithSeatLockOnce(
            ReadyIntent intent,
            LibraryReservationSeatSelection selection,
            Set<Long> staleSeatIds) {
        long seatId = selection.seatId();
        String lockName = redisProperties.seatLockName(seatId);
        Optional<LibraryDistributedLockClient.LockLease> lease;
        try {
            lease = lockClient.tryAcquire(lockName, redisProperties.getSeatLockWaitTime());
        } catch (InterruptedException exception) {
            // Fail-CLOSED: reserving without the lock would defeat the distributed
            // lock and risk a double-booking under contention / multi-pod. Treat a lock-acquire
            // interrupt as a transient "couldn't acquire" and defer the intent for a later retry
            // via the existing backoff machinery — NEVER reserve lock-less.
            Thread.currentThread().interrupt();
            log.warn("seat lock interrupted; deferring reservation for retry: seatId={}", seatId);
            redisMetrics.countSeatLock("deferred");
            redisMetrics.countFailure("seat_lock_acquire", exception);
            deferForRetry(intent, seatId, "Seat lock acquisition was interrupted; retrying later.");
            return SeatLockAttemptResult.completed();
        } catch (RuntimeException exception) {
            // Fail-CLOSED: same reasoning as the interrupt branch — a Redis/lock
            // failure must not let the worker reserve without holding the lock.
            log.warn("seat lock unavailable; deferring reservation for retry: seatId={}", seatId, exception);
            redisMetrics.countSeatLock("deferred");
            redisMetrics.countFailure("seat_lock_acquire", exception);
            deferForRetry(intent, seatId, "Seat lock was unavailable; retrying later.");
            return SeatLockAttemptResult.completed();
        }
        if (lease.isEmpty()) {
            // Could not acquire within the wait window: another pod currently holds the seat lock.
            // Defer for a later retry (consistent fail-closed handling of every "couldn't acquire"
            // outcome) rather than terminally failing — the next tick re-targets the same seat and
            // resolves cleanly (upstream "taken" → FAILED_RACE) or succeeds once the lock frees.
            redisMetrics.countSeatLock("skipped");
            deferForRetry(intent, seatId, "Another pod holds the seat reservation lock; retrying later.");
            return SeatLockAttemptResult.completed();
        }
        redisMetrics.countSeatLock("acquired");
        try {
            if (!hasCurrentOwner(intent.intent())) {
                transactions.failAuth(intent.intentId(), "MCP provider generation was revoked.");
                return SeatLockAttemptResult.completed();
            }
            Optional<LibraryReservationSeatSelection> freshSelection;
            try {
                freshSelection = seatSelector.findFreshAvailableSeat(
                        intent.intent(), selection, intent.token(), staleSeatIds);
            } catch (LibraryAuthRequiredException exception) {
                transactions.failAuth(intent.intentId(), "Library session was rejected by upstream.");
                return SeatLockAttemptResult.completed();
            } catch (RuntimeException exception) {
                if (!intent.intent().isImmediateReservation() && isTransientReadFailure(exception)) {
                    keepWaitingAfterReadFailure(intent.intentId(), exception);
                    return SeatLockAttemptResult.completed();
                }
                log.warn("library reservation intent fresh seat read failed: intentId={} seatId={}",
                        intent.intentId(), seatId, exception);
                transactions.failUpstream(intent.intentId(), "Unable to read fresh library seat availability.");
                return SeatLockAttemptResult.completed();
            }
            if (freshSelection.isEmpty()) {
                seatLost(intent, seatId, "Seat was already taken upstream.");
                return SeatLockAttemptResult.completed();
            }
            if (freshSelection.get().seatId() != seatId) {
                return SeatLockAttemptResult.retry(freshSelection.get());
            }
            if (!hasCurrentOwner(intent.intent())) {
                transactions.failAuth(intent.intentId(), "MCP provider generation was revoked.");
                return SeatLockAttemptResult.completed();
            }
            executeReservation(intent, seatId);
            return SeatLockAttemptResult.completed();
        } finally {
            try {
                lease.get().close();
            } catch (RuntimeException exception) {
                log.warn("seat lock release failed: seatId={}", seatId, exception);
                redisMetrics.countFailure("seat_lock_release", exception);
            }
        }
    }

    /**
     * Leaves the intent for a later attempt using the worker's existing retry machinery
     * (attemptCount / nextAttemptAt backoff → WAITING_FOR_SEAT), exactly as a normal
     * "no seat available yet" outcome. Used for fail-closed handling of any seat-lock
     * acquisition failure so a transient lock problem never results in a lock-less reservation.
     */
    private void deferForRetry(ReadyIntent intent, Long seatId, String reason) {
        log.debug("deferring reservation intent for retry: intentId={} seatId={} reason={}",
                intent.intentId(), seatId, reason);
        transactions.returnToWaiting(intent.intentId());
    }

    // A wait keeps waiting when the seat list cannot be read (ADR 0108): Pyxis or our own limiter
    // refusing a read for a moment says nothing about the wait. Nothing was written yet; the normal
    // backoff paces the next look and expireWaiting still ends the wait at its deadline.
    private static boolean isTransientReadFailure(RuntimeException exception) {
        return exception instanceof ConnectorTimeoutException
                || exception instanceof ConnectorUnavailableException
                || exception instanceof ConnectorRateLimitedException
                || exception instanceof CallNotPermittedException
                || exception instanceof RequestNotPermitted
                || exception instanceof BulkheadFullException;
    }

    private void keepWaitingAfterReadFailure(Long intentId, RuntimeException exception) {
        log.warn("library seat list unreadable; wait keeps waiting: intentId={} error={}",
                intentId, exception.getClass().getSimpleName());
        transactions.returnToWaiting(intentId,
                "Library seat availability could not be read right now. Waiting to look again.");
    }

    private void executeReservation(ReadyIntent intent, Long seatId) {
        if (intent.intent().getOwnerMcpSessionId() == null || mcpAuthService == null) {
            executeReservationUpstream(intent, seatId);
            return;
        }
        try {
            mcpAuthService.executeWhileProviderCredentialCurrent(
                    intent.intent().getOwnerMcpSessionId(),
                    McpProviderType.LIBRARY,
                    intent.intent().getSessionKey(),
                    () -> {
                        String currentToken = sessionStore.token(intent.intent().getSessionKey())
                                .orElse(null);
                        if (currentToken == null) {
                            transactions.failAuth(
                                    intent.intentId(),
                                    "Library session token is missing or expired.");
                            return null;
                        }
                        executeReservationUpstream(
                                new ReadyIntent(intent.intent(), currentToken, intent.selection()),
                                seatId);
                        return null;
                    });
        } catch (McpProviderCredentialRevokedException exception) {
            transactions.failAuth(intent.intentId(), "MCP provider generation was revoked.");
        }
    }

    private void executeReservationUpstream(ReadyIntent intent, Long seatId) {
        try {
            LibraryReservationResult result = reservationConnector.reserve(
                    intent.token(), new LibraryReservationRequest(seatId));
            transactions.succeed(intent.intentId(), seatId, successMessage(result));
            refusals.remove(intent.intentId());
            seatEventPublisher.reserve(result.roomId(), result.seatId() == null ? seatId : result.seatId());
            sessionStore.recordSuccess(intent.intent().getSessionKey());
        } catch (LibrarySeatNotAvailableException exception) {
            refused(intent, seatId, exception.getPyxisCode());
        } catch (LibraryAuthRequiredException exception) {
            transactions.failAuth(intent.intentId(), "Library session was rejected by upstream.");
            sessionStore.recordAuthFailure(intent.intent().getSessionKey());
        } catch (ConnectorTimeoutException exception) {
            transactions.failUpstream(intent.intentId(), "Library reservation upstream timed out.");
        } catch (RuntimeException exception) {
            log.warn("library reservation intent reserve failed: intentId={} seatId={}",
                    intent.intentId(), seatId, exception);
            transactions.failUpstream(intent.intentId(), "Library reservation upstream failed.");
        }
    }

    /**
     * The chosen seat could not be reserved. A confirmed one-off reservation ends here; a wait the
     * user registered keeps waiting (with backoff) for another matching seat until it expires.
     */
    private void seatLost(ReadyIntent intent, Long seatId, String reason) {
        if (intent.intent().isImmediateReservation()) {
            transactions.failRace(intent.intentId(), seatId, reason);
        } else {
            transactions.returnToWaiting(intent.intentId(), reason + " Waiting for another seat.");
        }
    }

    /**
     * The library refused the reservation. A seat taken first keeps a wait looking; a room out of
     * its reservable hours is skipped by this wait for the rest of the day; any other refusal
     * repeated, or too many refusals in all, end the wait instead of posting again and again.
     */
    private void refused(ReadyIntent intent, Long seatId, String code) {
        String pyxisCode = code == null ? "" : code;
        boolean outOfHours = pyxisCode.contains("notAvailablePeriod");
        String reason = outOfHours
                ? "Seat cannot be reserved right now: outside the room's reservable hours."
                : pyxisCode.contains("occupied") || pyxisCode.isBlank()
                        ? "Seat was already taken upstream."
                        : "The library refused the reservation (" + pyxisCode + ").";
        if (intent.intent().isImmediateReservation()) {
            transactions.failRace(intent.intentId(), seatId, reason);
            return;
        }
        Refusals updated = refusals.compute(intent.intentId(), (id, previous) ->
                (previous == null ? Refusals.none(today()) : previous.on(today()))
                        .after(pyxisCode, outOfHours ? intent.selection().roomId() : null));
        boolean taken = pyxisCode.contains("occupied") || pyxisCode.isBlank();
        if (updated.total() >= MAX_REFUSALS
                || (!outOfHours && !taken && updated.sameInARow() >= MAX_SAME_REFUSALS_IN_A_ROW)) {
            refusals.remove(intent.intentId());
            transactions.failUpstream(intent.intentId(),
                    reason + " The library refused this wait " + updated.total()
                            + " times, so the wait was stopped.");
            return;
        }
        transactions.returnToWaiting(intent.intentId(), reason
                + (outOfHours ? " Skipping that room today; waiting for another seat."
                        : " Waiting for another seat."));
    }

    private Set<Integer> closedRoomsToday(Long intentId) {
        Refusals memory = refusals.get(intentId);
        return memory == null || !memory.day().equals(today()) ? Set.of() : memory.closedRooms();
    }

    private static LocalDate today() {
        return LocalDate.now(SEOUL);
    }

    private record Refusals(LocalDate day, Set<Integer> closedRooms, String lastCode, int sameInARow, int total) {

        static Refusals none(LocalDate day) {
            return new Refusals(day, Set.of(), "", 0, 0);
        }

        /** Rooms closed for the hours of one day only. */
        Refusals on(LocalDate today) {
            return day.equals(today) ? this : new Refusals(today, Set.of(), lastCode, sameInARow, total);
        }

        Refusals after(String code, Integer closedRoom) {
            Set<Integer> rooms = closedRoom == null ? closedRooms : plus(closedRooms, closedRoom);
            return new Refusals(day, rooms, code, code.equals(lastCode) ? sameInARow + 1 : 1, total + 1);
        }

        private static Set<Integer> plus(Set<Integer> rooms, int room) {
            Set<Integer> copy = new LinkedHashSet<>(rooms);
            copy.add(room);
            return Set.copyOf(copy);
        }
    }

    private void recoverExpiredLeases() {
        List<LibraryReservationIntent> expiredLeases = transactions.claimExpiredLeases();
        for (LibraryReservationIntent intent : expiredLeases) {
            if (!hasCurrentOwner(intent)) {
                transactions.failAuth(intent.getId(), "MCP provider generation was revoked.");
                continue;
            }
            String token = sessionStore.token(intent.getSessionKey()).orElse(null);
            if (token == null) {
                transactions.failAuth(intent.getId(), "Library session token is missing while recovering an expired lease.");
                continue;
            }
            try {
                Optional<LibraryReservationResult> current = reservationConnector.getCurrentCharge(token);
                if (current.isPresent()) {
                    transactions.succeed(
                            intent.getId(),
                            intent.getTargetSeatId(),
                            "Recovered reservation after worker lease expiry: " + successMessage(current.get()));
                    LibraryReservationResult result = current.get();
                    seatEventPublisher.reserve(
                            result.roomId(),
                            result.seatId() == null ? intent.getTargetSeatId() : result.seatId());
                } else {
                    transactions.failUpstream(
                            intent.getId(),
                            "Worker lease expired and current charge did not confirm a reservation.");
                }
            } catch (LibraryAuthRequiredException exception) {
                transactions.failAuth(intent.getId(), "Library session was rejected while recovering an expired lease.");
            } catch (RuntimeException exception) {
                log.warn("library reservation intent reaper failed: intentId={}", intent.getId(), exception);
                transactions.failUpstream(intent.getId(), "Unable to verify reservation after worker lease expiry.");
            }
        }
    }

    private static String successMessage(LibraryReservationResult result) {
        return "%s %s reserved, chargeId=%d, time=%s~%s".formatted(
                result.roomName(),
                result.seatCode(),
                result.chargeId(),
                result.beginTime(),
                result.endTime());
    }

    private boolean hasCurrentOwner(LibraryReservationIntent intent) {
        if (intent.getOwnerMcpSessionId() == null || mcpAuthService == null) {
            return true;
        }
        return mcpAuthService.ownsProviderCredential(
                intent.getOwnerMcpSessionId(),
                McpProviderType.LIBRARY,
                intent.getSessionKey());
    }

    private record ReadyIntent(
            LibraryReservationIntent intent,
            String token,
            LibraryReservationSeatSelection selection) {

        Long intentId() {
            return intent.getId();
        }
    }

    private record SeatLockAttemptResult(boolean done, Optional<LibraryReservationSeatSelection> nextSelection) {

        static SeatLockAttemptResult completed() {
            return new SeatLockAttemptResult(true, Optional.empty());
        }

        static SeatLockAttemptResult retry(LibraryReservationSeatSelection selection) {
            return new SeatLockAttemptResult(false, Optional.of(selection));
        }
    }
}
