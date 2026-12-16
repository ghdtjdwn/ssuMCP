package com.ssuai.domain.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.ssuai.domain.action.ActionAudit;
import com.ssuai.domain.action.ActionService;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.McpAuthService;
import com.ssuai.domain.auth.mcp.McpProviderCredentialRevokedException;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.domain.library.events.LibrarySeatEventPublisher;
import com.ssuai.domain.library.reservation.LibraryCancelRequest;
import com.ssuai.domain.library.reservation.LibraryReservationConnector;
import com.ssuai.domain.library.reservation.LibraryReservationRequest;
import com.ssuai.domain.library.reservation.LibraryReservationResult;
import com.ssuai.domain.library.reservation.LibrarySwapRequest;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentStatus;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentTransactions;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentView;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;

class ConfirmActionMcpToolTests {

    private static final String SESSION_ID = "mcp-session";
    private static final String SESSION_KEY = "library-key";
    private static final String TOKEN = "pyxis-token";
    private static final long ACTION_ID = 77L;

    private ActionService actionService;
    private LibrarySessionStore sessionStore;
    private LibraryReservationConnector reservationConnector;
    private LibraryReservationIntentTransactions intentTransactions;
    private LibrarySeatEventPublisher seatEventPublisher;
    private McpAuthHelper authHelper;
    private McpAuthService mcpAuthService;
    private ConfirmActionMcpTool tool;

    @BeforeEach
    void setUp() {
        actionService = mock(ActionService.class);
        sessionStore = mock(LibrarySessionStore.class);
        reservationConnector = mock(LibraryReservationConnector.class);
        intentTransactions = mock(LibraryReservationIntentTransactions.class);
        seatEventPublisher = mock(LibrarySeatEventPublisher.class);
        authHelper = mock(McpAuthHelper.class);
        mcpAuthService = mock(McpAuthService.class);
        tool = new ConfirmActionMcpTool(
                actionService,
                sessionStore,
                reservationConnector,
                intentTransactions,
                seatEventPublisher,
                authHelper,
                mcpAuthService);

        doAnswer(invocation -> ((Supplier<?>) invocation.getArgument(3)).get())
                .when(mcpAuthService)
                .executeWhileProviderCredentialCurrent(
                        eq(SESSION_ID), eq(McpProviderType.LIBRARY), eq(SESSION_KEY), any());

        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(SESSION_KEY, SESSION_ID)));
        when(sessionStore.token(SESSION_KEY)).thenReturn(Optional.of(TOKEN));
    }

    @Test
    void confirmBeyondTheConcurrencyBoundIsTurnedAwayBusyAndLeavesTheActionPending() throws Exception {
        McpPrivateToolResponse<String> done = McpPrivateToolResponse.ok(SESSION_ID, "LIBRARY", "done");
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            return done;
        }).when(mcpAuthService).executeWhileProviderCredentialCurrent(
                eq(SESSION_ID), eq(McpProviderType.LIBRARY), eq(SESSION_KEY), any());
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<McpPrivateToolResponse<String>>> inFlight = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                inFlight.add(pool.submit(() -> tool.confirmAction(SESSION_ID, ACTION_ID)));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> tool.confirmAction(SESSION_ID, ACTION_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("잠시 후 다시 시도");
            verify(mcpAuthService, times(4)).executeWhileProviderCredentialCurrent(
                    eq(SESSION_ID), eq(McpProviderType.LIBRARY), eq(SESSION_KEY), any());
            verify(actionService, never()).findActivePendingMcpActions(any(), any());
            verify(actionService, never()).claimPendingMcpActionById(any(), any(), anyLong());
            verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());

            release.countDown();
            for (Future<McpPrivateToolResponse<String>> call : inFlight) {
                assertThat(call.get(5, TimeUnit.SECONDS)).isSameAs(done);
            }
        } finally {
            pool.shutdownNow();
        }
        // Permits came back on success: more than four confirms in a row all get through.
        for (int i = 0; i < 5; i++) {
            assertThat(tool.confirmAction(SESSION_ID, ACTION_ID)).isSameAs(done);
        }
    }

    @Test
    void confirmPermitIsReleasedWhenTheConfirmThrows() {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            calls.incrementAndGet();
            throw new IllegalStateException("boom");
        }).when(mcpAuthService).executeWhileProviderCredentialCurrent(
                eq(SESSION_ID), eq(McpProviderType.LIBRARY), eq(SESSION_KEY), any());

        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> tool.confirmAction(SESSION_ID, ACTION_ID))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("boom");
        }
        assertThat(calls).hasValue(6);
    }

    @Test
    void revokedCredentialFenceDeniesBeforeClaimOrUpstreamWrite() {
        doThrow(new McpProviderCredentialRevokedException())
                .when(mcpAuthService)
                .executeWhileProviderCredentialCurrent(
                        eq(SESSION_ID), eq(McpProviderType.LIBRARY), eq(SESSION_KEY), any());
        when(authHelper.<String>buildAuthRequired(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(McpPrivateToolResponse.authRequired(
                        SESSION_ID, McpProviderType.LIBRARY.name(), "https://auth.invalid", Instant.now()));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, ACTION_ID);

        assertThat(response.status()).isEqualTo("AUTH_REQUIRED");
        verify(actionService, never()).claimPendingMcpActionById(any(), any(), any());
        verify(sessionStore, never()).token(any());
        verify(reservationConnector, never()).discharge(any(), anyLong());
        verify(reservationConnector, never()).reserve(any(), any());
    }

    @Test
    void reservationConfirmReturnsAcceptedImmediatelyWithoutCompletingAudit() {
        // C1 fix: confirm_action for a reserve action NEVER waits for the async worker to
        // resolve the intent — it creates the intent and returns ACCEPTED right away. It must
        // NOT write the audit terminal outcome (the worker finalizes the linked audit in the
        // same transaction that makes the intent terminal — single source of truth), and it must
        // NEVER even read the intent's status back (that would still be an observe step, just a
        // one-shot poll instead of a loop — this proves there's no lingering read either).
        reservationAction();
        when(intentTransactions.createImmediateReservation(
                eq(SESSION_ID), eq(SESSION_KEY), eq(ACTION_ID), eq(3179L),
                eq(ActionService.ACTION_TTL)))
                .thenReturn(intentView(11L, LibraryReservationIntentStatus.REQUESTED, null));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data())
                .contains("접수")
                .contains("intentId=11")
                .contains("get_library_wait_status");
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
        verify(reservationConnector, never()).reserve(eq(TOKEN), any(LibraryReservationRequest.class));
        verify(intentTransactions, never()).findById(any());
    }

    @Test
    void reservationConfirmNeverBlocksTheCallingThreadEvenWhenTheWorkerNeverResolves() {
        // Thread-model proof for C1: with the intent stubbed to represent a worker that never
        // finishes (findById would forever return a non-terminal status, IF confirm_action ever
        // called it — it must not), confirm_action still returns essentially instantly. Before
        // this fix, this exact scenario would have held the calling thread for the full
        // reservationIntentWait (up to 8s in production) via a sleep/poll loop.
        reservationAction();
        when(intentTransactions.createImmediateReservation(
                eq(SESSION_ID), eq(SESSION_KEY), eq(ACTION_ID), eq(3179L),
                eq(ActionService.ACTION_TTL)))
                .thenReturn(intentView(14L, LibraryReservationIntentStatus.REQUESTED, null));
        when(intentTransactions.findById(14L))
                .thenReturn(Optional.of(intentView(14L, LibraryReservationIntentStatus.RESERVING, null)));

        long startNanos = System.nanoTime();
        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);
        long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000;

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data()).contains("intentId=14");
        // Generous bound (real servlet-thread math: 200 threads / 8s ceiling before this fix vs.
        // effectively unbounded throughput after) — a regression to any sleep/poll loop, even a
        // short one, would still fail this on a loaded CI box far below the old 8s.
        assertThat(elapsedMillis).isLessThan(2_000);
        verify(intentTransactions, never()).findById(any());
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
    }

    @Test
    void cancelNotAvailableStateReturnsUserFriendlyMessage() {
        ActionAudit action = claimableAction(LibraryCancelMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibraryCancelRequest.class))
                .thenReturn(new LibraryCancelRequest(1966693L));
        doThrow(new LibrarySeatNotAvailableException("warning.smuf.notAvailableState"))
                .when(reservationConnector).discharge(TOKEN, 1966693L);

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data())
                .contains("아직 입실 전")
                .contains("반납할 수 없어요")
                .contains("자동 취소");
        verify(actionService).completeMcpActionDurably(
                ACTION_ID, ActionService.OUTCOME_FAILURE_UPSTREAM, "미입실 상태로 반납 불가");
    }

    @Test
    void cancelSuccessPublishesSeatEventAfterDischarge() {
        ActionAudit action = claimableAction(LibraryCancelMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibraryCancelRequest.class))
                .thenReturn(new LibraryCancelRequest(1966693L, 54, 926L));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        verify(reservationConnector).discharge(TOKEN, 1966693L);
        verify(actionService).completeMcpActionDurably(eq(ACTION_ID), eq(ActionService.OUTCOME_SUCCESS), any());
        verify(seatEventPublisher).cancel(54, 926L);
    }

    @Test
    void cancelUnknownWriteOutcomeStaysExecutingForReconciliation() {
        ActionAudit action = claimableAction(LibraryCancelMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibraryCancelRequest.class))
                .thenReturn(new LibraryCancelRequest(1966693L, 54, 926L));
        doThrow(new ConnectorTimeoutException())
                .when(reservationConnector).discharge(TOKEN, 1966693L);

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("EXECUTION_PENDING");
        assertThat(response.retryable()).isFalse();
        assertThat(response.data()).contains("다시 실행하지 말고");
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
        verify(seatEventPublisher, never()).cancel(any(), anyLong());
    }

    @Test
    void swapNotAvailableStateKeepsCurrentReservationAndDoesNotReserveNewSeat() {
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L));
        doThrow(new LibrarySeatNotAvailableException("warning.smuf.notAvailableState"))
                .when(reservationConnector).discharge(TOKEN, 1966693L);

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data())
                .contains("아직 입실 전")
                .contains("자리 변경을 할 수 없어요")
                .contains("기존 예약은 그대로 유지");
        verify(reservationConnector, never()).reserve(eq(TOKEN), any(LibraryReservationRequest.class));
        verify(actionService).completeMcpActionDurably(
                ACTION_ID, ActionService.OUTCOME_FAILURE_UPSTREAM, "미입실 상태로 이석 불가");
    }

    @Test
    void swapSuccessPublishesDischargeAndReserveEvents() {
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(3179L)))
                .thenReturn(new LibraryReservationResult(
                        200L,
                        "room",
                        "74",
                        "09:00",
                        "13:00",
                        58,
                        3179L));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        verify(seatEventPublisher).swapDischarge(54, 926L);
        verify(seatEventPublisher).swapReserve(58, 3179L);
        verify(actionService).completeMcpActionDurably(eq(ACTION_ID), eq(ActionService.OUTCOME_SUCCESS), any());
    }

    @Test
    void swapDischargeUnknownOutcomeDoesNotReserveOrComplete() {
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        doThrow(new ConnectorTimeoutException())
                .when(reservationConnector).discharge(TOKEN, 1966693L);

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("EXECUTION_PENDING");
        verify(reservationConnector, never()).reserve(any(), any());
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
        verify(seatEventPublisher, never()).swapDischarge(any(), anyLong());
    }

    @Test
    void swapTargetUnknownOutcomeDoesNotCompensateOrComplete() {
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(3179L)))
                .thenThrow(new ConnectorTimeoutException());

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("EXECUTION_PENDING");
        verify(reservationConnector, never()).reserve(TOKEN, new LibraryReservationRequest(926L));
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
        verify(seatEventPublisher).swapDischarge(54, 926L);
        verify(seatEventPublisher, never()).swapReserve(any(), anyLong());
    }

    @Test
    void swapTargetReserveFailsButCompensationReReservesOriginalSeat() {
        // Non-atomic swap: old seat discharged, new seat taken upstream. The
        // compensating re-reservation of the ORIGINAL seat succeeds → swap reported as failed but
        // the original seat is retained, and the old seat is re-published as reserved.
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        // First reserve = new seat → race; second reserve = compensating old seat → success.
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(3179L)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.smuf.seatTaken"));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(926L)))
                .thenReturn(new LibraryReservationResult(180L, "room", "12", "09:00", "13:00", 54, 926L));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data())
                .contains("기존 좌석은 다시 예약해 그대로 유지")
                .contains("3179");
        // Compensating call verified, original seat re-published as reserved.
        verify(reservationConnector).reserve(TOKEN, new LibraryReservationRequest(926L));
        verify(seatEventPublisher).swapDischarge(54, 926L);
        verify(seatEventPublisher).swapReserve(54, 926L);
        verify(actionService).completeMcpActionDurably(eq(ACTION_ID), eq(ActionService.OUTCOME_FAILURE_RACE), any());
    }

    @Test
    void swapTargetReserveFailsAndCompensationFailsReturnsPartialFailure() {
        // Worst case: old seat discharged, new seat reserve fails upstream, AND the
        // compensating re-reservation of the original seat ALSO fails (old seat taken in between).
        // → PARTIAL_FAILURE: user holds NO seat, clear message, warn log, old seat left free.
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(3179L)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.smuf.seatTaken"));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(926L)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.smuf.seatTaken"));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data())
                .contains("현재 예약된 좌석이 하나도 없는")
                .contains("3179");
        verify(reservationConnector).reserve(TOKEN, new LibraryReservationRequest(926L));
        // Old seat stays free in the map (compensation failed): only the discharge event published.
        verify(seatEventPublisher).swapDischarge(54, 926L);
        verify(seatEventPublisher, never()).swapReserve(any(), anyLong());
        verify(actionService).completeMcpActionDurably(eq(ACTION_ID), eq(ActionService.OUTCOME_PARTIAL_FAILURE), any());
    }

    @Test
    void swapCompensationUnknownOutcomeStaysExecuting() {
        ActionAudit action = claimableAction(LibrarySwapMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibrarySwapRequest.class))
                .thenReturn(new LibrarySwapRequest(1966693L, 3179L, 54, 926L));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(3179L)))
                .thenThrow(new LibrarySeatNotAvailableException("warning.smuf.seatTaken"));
        when(reservationConnector.reserve(TOKEN, new LibraryReservationRequest(926L)))
                .thenThrow(new ConnectorTimeoutException());

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("EXECUTION_PENDING");
        verify(actionService, never()).completeMcpActionDurably(anyLong(), any(), any());
        verify(seatEventPublisher).swapDischarge(54, 926L);
        verify(seatEventPublisher, never()).swapReserve(any(), anyLong());
    }

    @Test
    void explicitActionIdConfirmsThatExactAction() {
        // Caller passes a specific action_id; it is owned + PENDING, so it is claimed by id
        // (not by "latest") and executed.
        ActionAudit action = ActionAudit.pendingForMcp(
                SESSION_ID, SESSION_KEY, LibraryCancelMcpTool.ACTION_TYPE,
                LibraryCancelMcpTool.ACTION_TYPE, "{}", Instant.now());
        ReflectionTestUtils.setField(action, "id", ACTION_ID);
        when(actionService.claimPendingMcpActionById(SESSION_ID, SESSION_KEY, ACTION_ID))
                .thenReturn(action);
        when(actionService.payload(action, LibraryCancelRequest.class))
                .thenReturn(new LibraryCancelRequest(1966693L, 54, 926L));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, ACTION_ID);

        assertThat(response.status()).isEqualTo("OK");
        verify(reservationConnector).discharge(TOKEN, 1966693L);
        verify(actionService).completeMcpActionDurably(eq(ACTION_ID), eq(ActionService.OUTCOME_SUCCESS), any());
        // No-id "latest" lookup must NOT be consulted when an explicit id is given.
        verify(actionService, never()).findActivePendingMcpActions(any(), any());
    }

    @Test
    void explicitActionIdNotOwnedIsDeniedWithoutExecuting() {
        // The id belongs to another session/owner (or is unknown): the ownership-filtered
        // locked claim finds nothing and raises NoPendingActionException. confirm_action must
        // deny with a clear error and must NEVER execute a different action.
        long foreignActionId = 999L;
        when(actionService.claimPendingMcpActionById(SESSION_ID, SESSION_KEY, foreignActionId))
                .thenThrow(new ActionService.NoPendingActionException());

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, foreignActionId);

        assertThat(response.status()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.code()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.data()).contains("본인 세션의 액션이 아닙니다");
        // Executor/connector untouched: no cross-owner or fallback execution.
        verify(reservationConnector, never()).discharge(any(), anyLong());
        verify(reservationConnector, never()).reserve(any(), any(LibraryReservationRequest.class));
        verify(intentTransactions, never()).createImmediateReservation(
                any(), any(), anyLong(), anyLong(), any());
    }

    @Test
    void explicitActionIdExpiredIsDeniedWithoutExecuting() {
        // Owned + PENDING but past its TTL: the locked claim marks it EXPIRED and throws.
        when(actionService.claimPendingMcpActionById(SESSION_ID, SESSION_KEY, ACTION_ID))
                .thenThrow(new ActionService.ActionExpiredException());

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, ACTION_ID);

        assertThat(response.status()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.code()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.data()).contains("만료");
        verify(reservationConnector, never()).discharge(any(), anyLong());
        verify(reservationConnector, never()).reserve(any(), any(LibraryReservationRequest.class));
    }

    @Test
    void noIdWithZeroPendingReturnsNothingToConfirm() {
        when(actionService.findActivePendingMcpActions(SESSION_ID, SESSION_KEY))
                .thenReturn(List.of());

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.code()).isEqualTo("NO_PENDING_ACTION");
        assertThat(response.data()).contains("대기 중인 액션이 없습니다");
        verify(actionService, never()).claimPendingMcpActionById(any(), any(), any());
        verify(reservationConnector, never()).discharge(any(), anyLong());
    }

    @Test
    void noIdWithMultiplePendingRefusesAndAsksForActionId() {
        // Reachable either via a concurrent-prepare race, OR — since ADR 0086 scoped supersede
        // to (actionType, targetKey) — via two legitimately different concurrent actions of the
        // same owner (e.g. two different pending seat reservations). Either way confirm must
        // refuse, not guess, and must list every candidate action_id so the caller can pick.
        ActionAudit a = ActionAudit.pendingForMcp(
                SESSION_ID, SESSION_KEY, LibraryCancelMcpTool.ACTION_TYPE,
                LibraryCancelMcpTool.ACTION_TYPE, "{}", Instant.now());
        ReflectionTestUtils.setField(a, "id", 101L);
        ActionAudit b = ActionAudit.pendingForMcp(
                SESSION_ID, SESSION_KEY, LibraryReservationMcpTool.ACTION_TYPE,
                LibraryReservationMcpTool.ACTION_TYPE, "{}", Instant.now());
        ReflectionTestUtils.setField(b, "id", 102L);
        when(actionService.findActivePendingMcpActions(SESSION_ID, SESSION_KEY))
                .thenReturn(List.of(a, b));

        McpPrivateToolResponse<String> response = tool.confirmAction(SESSION_ID, null);

        assertThat(response.status()).isEqualTo("ACTION_CONFLICT");
        assertThat(response.code()).isEqualTo("ACTION_CONFLICT");
        assertThat(response.data())
                .contains("action_id를 지정")
                .contains("action_id=101")
                .contains("action_id=102");
        verify(actionService, never()).claimPendingMcpActionById(any(), any(), any());
        verify(reservationConnector, never()).discharge(any(), anyLong());
        verify(reservationConnector, never()).reserve(any(), any(LibraryReservationRequest.class));
    }

    private ActionAudit reservationAction() {
        ActionAudit action = claimableAction(LibraryReservationMcpTool.ACTION_TYPE);
        when(actionService.payload(action, LibraryReservationRequest.class))
                .thenReturn(new LibraryReservationRequest(3179L));
        return action;
    }

    private ActionAudit claimableAction(String actionType) {
        ActionAudit action = ActionAudit.pendingForMcp(
                SESSION_ID, SESSION_KEY, actionType, actionType, "{}", Instant.now());
        ReflectionTestUtils.setField(action, "id", ACTION_ID);
        // No-id confirm path: exactly one active pending action, claimed by its id.
        when(actionService.findActivePendingMcpActions(SESSION_ID, SESSION_KEY))
                .thenReturn(List.of(action));
        when(actionService.claimPendingMcpActionById(SESSION_ID, SESSION_KEY, ACTION_ID))
                .thenReturn(action);
        return action;
    }

    private static LibraryReservationIntentView intentView(
            Long intentId,
            LibraryReservationIntentStatus status,
            String outcomeMessage) {
        Instant now = Instant.now();
        boolean terminal = status != LibraryReservationIntentStatus.REQUESTED;
        return new LibraryReservationIntentView(
                intentId,
                status,
                0,
                now,
                now.plusSeconds(300),
                terminal ? now : null,
                terminal ? status.name() : null,
                outcomeMessage,
                3179L,
                ACTION_ID);
    }
}
