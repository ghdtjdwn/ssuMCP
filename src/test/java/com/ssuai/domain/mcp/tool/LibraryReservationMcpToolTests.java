package com.ssuai.domain.mcp.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;

import com.ssuai.domain.action.ActionAudit;
import com.ssuai.domain.action.ActionService;
import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.domain.library.recommendation.LibrarySeatCatalogService;
import com.ssuai.domain.library.dto.PyxisSeatInfo;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService.LiveSeatLocation;
import com.ssuai.domain.library.reservation.LibraryPrepareResult;
import com.ssuai.domain.library.reservation.LibraryReservationConnector;

class LibraryReservationMcpToolTests {

    private static final Instant EXPIRES = Instant.parse("2026-06-05T10:05:00Z");
    private static final String SESSION_ID = "session-abc";
    private static final String SESSION_KEY = "key-xyz";
    private static final String TOKEN = "pyxis-tok";

    private ActionService actionService;
    private LibrarySessionStore sessionStore;
    private LibraryReservationConnector reservationConnector;
    private LibraryAvailableSeatsService availableSeatsService;
    private McpAuthHelper authHelper;
    private LibraryReservationMcpTool tool;

    @BeforeEach
    void setUp() {
        actionService = mock(ActionService.class);
        sessionStore = mock(LibrarySessionStore.class);
        reservationConnector = mock(LibraryReservationConnector.class);
        availableSeatsService = mock(LibraryAvailableSeatsService.class);
        authHelper = mock(McpAuthHelper.class);
        tool = new LibraryReservationMcpTool(
                actionService, sessionStore, reservationConnector, new LibrarySeatCatalogService(),
                availableSeatsService, authHelper);
    }

    @Test
    void localPyxisRefusalsMapToKoreanRetryLaterMessage() {
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(SESSION_KEY, SESSION_ID)));
        when(sessionStore.token(SESSION_KEY)).thenReturn(Optional.of(TOKEN));
        when(reservationConnector.getCurrentCharge(TOKEN))
                .thenThrow(RequestNotPermitted.createRequestNotPermitted(RateLimiter.ofDefaults("pyxis-read-rl")))
                .thenThrow(BulkheadFullException.createBulkheadFullException(Bulkhead.ofDefaults("pyxis")));

        for (int call = 0; call < 2; call++) {
            assertThatThrownBy(() -> tool.prepareReserveLibrarySeat(SESSION_ID, "3179"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("도서관 좌석")
                    .hasMessageContaining("잠시 후 다시 시도")
                    .hasMessageNotContaining("pyxis");
        }
    }

    @Test
    void returnsAuthRequiredWhenNoSession() {
        McpPrivateToolResponse<LibraryPrepareResult> stub =
                McpPrivateToolResponse.authRequired(null, "LIBRARY", "https://login.url", EXPIRES);
        when(authHelper.resolvePrincipal(null, McpProviderType.LIBRARY)).thenReturn(Optional.empty());
        when(authHelper.<LibraryPrepareResult>buildAuthRequired(null, McpProviderType.LIBRARY)).thenReturn(stub);

        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(null, "3179");

        assertThat(response.status()).isEqualTo("AUTH_REQUIRED");
        assertThat(response.provider()).isEqualTo("LIBRARY");
        verifyNoInteractions(sessionStore);
        verifyNoInteractions(actionService);
    }

    @Test
    void prepareMessageShowsVisibleSeatLabelNotExternalSeatId() {
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(SESSION_KEY, SESSION_ID)));
        when(sessionStore.token(SESSION_KEY)).thenReturn(Optional.of(TOKEN));
        when(reservationConnector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        ActionAudit audit1 = mockAudit(1L);
        when(actionService.createPendingMcpAction(any(), any(), any(), any(), any()))
                .thenReturn(audit1);

        liveSeat(3196, 57, "마루열람실(6F)", "91", "available");
        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "3196");

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data().message())
                .contains("마루열람실(6F) 91번 좌석")
                .contains("confirm_action")
                .doesNotContain("3196번");
        // Target key = the seat id (ADR 0086): re-preparing a reserve for the SAME seat
        // supersedes the prior pending reserve of that seat; a different seat does not.
        verify(actionService).createPendingMcpAction(
                eq(SESSION_ID), eq(SESSION_KEY), eq(LibraryReservationMcpTool.ACTION_TYPE),
                eq("3196"), any());
    }

    @Test
    void prepareWarnsWhenSeatIsGraduateOnly() {
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(SESSION_KEY, SESSION_ID)));
        when(sessionStore.token(SESSION_KEY)).thenReturn(Optional.of(TOKEN));
        when(reservationConnector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
        ActionAudit audit2 = mockAudit(2L);
        when(actionService.createPendingMcpAction(any(), any(), any(), any(), any()))
                .thenReturn(audit2);

        liveSeat(3044, 58, "대학원열람실(6F)", "1", "available");
        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "3044");

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data().message()).contains("대학원 전용");
    }

    private void stubLinkedSession() {
        when(authHelper.resolvePrincipal(SESSION_ID, McpProviderType.LIBRARY))
                .thenReturn(Optional.of(new McpAuthHelper.ResolvedPrincipal(SESSION_KEY, SESSION_ID)));
        when(sessionStore.token(SESSION_KEY)).thenReturn(Optional.of(TOKEN));
        when(reservationConnector.getCurrentCharge(TOKEN)).thenReturn(Optional.empty());
    }

    @Test
    void previewNamesTheSeatFromLiveDataNotFromTheCatalog() {
        stubLinkedSession();
        ActionAudit audit3 = mockAudit(3L);
        when(actionService.createPendingMcpAction(any(), any(), any(), any(), any())).thenReturn(audit3);
        // The catalog says 3196 is 마루열람실(6F) 91; the live list says it is 오픈열람실(2F) 7.
        liveSeat(3196, 54, "오픈열람실(2F)", "7", "available");

        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "3196");

        assertThat(response.data().message()).contains("오픈열람실(2F) 7번 좌석").doesNotContain("마루열람실");
    }

    @Test
    void doesNotCreateAPendingActionForASeatThatDoesNotExistLive() {
        stubLinkedSession();
        when(availableSeatsService.findSeat(eq(99999999L), eq(SESSION_KEY), any())).thenReturn(Optional.empty());

        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "99999999");

        assertThat(response.status()).isEqualTo("OK");
        assertThat(response.data().code()).isEqualTo("SEAT_NOT_FOUND");
        assertThat(response.data().actionId()).isNull();
        verifyNoInteractions(actionService);
    }

    @Test
    void doesNotCreateAPendingActionForASeatThatIsNotAvailable() {
        stubLinkedSession();
        liveSeat(3106, 57, "마루열람실(6F)", "1", "occupied");

        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "3106");

        assertThat(response.data().code()).isEqualTo("SEAT_UNAVAILABLE");
        assertThat(response.data().actionId()).isNull();
        assertThat(response.data().message()).contains("마루열람실(6F) 1번 좌석").contains("사용 중")
                .contains("wait_for_library_seat");
        verifyNoInteractions(actionService);
    }

    @Test
    void doesNotPrepareASeatInARoomOutOfItsReservablePeriod() {
        stubLinkedSession();
        liveSeat(3358, 60, "숭실멀티라운지(5F)", "1", "closed");

        McpPrivateToolResponse<LibraryPrepareResult> response =
                tool.prepareReserveLibrarySeat(SESSION_ID, "3358");

        assertThat(response.data().code()).isEqualTo("SEAT_UNAVAILABLE");
        assertThat(response.data().actionId()).isNull();
        assertThat(response.data().message()).contains("숭실멀티라운지(5F) 1번 좌석")
                .contains("예약을 받지 않는 기간")
                .doesNotContain("wait_for_library_seat");
        verifyNoInteractions(actionService);
    }

    private void liveSeat(long id, int roomId, String roomName, String label, String status) {
        when(availableSeatsService.findSeat(eq(id), eq(SESSION_KEY), any()))
                .thenReturn(Optional.of(new LiveSeatLocation(
                        roomId, roomName, new PyxisSeatInfo((int) id, label, "일반용", status, 0, 0))));
    }

    private static ActionAudit mockAudit(long id) {
        ActionAudit audit = mock(ActionAudit.class);
        when(audit.getId()).thenReturn(id);
        return audit;
    }
}
