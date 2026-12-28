package com.ssuai.domain.mcp.tool;

import java.time.Duration;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentTransactions;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentStatus;
import com.ssuai.domain.library.reservation.intent.LibraryReservationIntentView;
import com.ssuai.domain.library.reservation.intent.LibraryReservationPreferenceNormalizer;
import com.ssuai.domain.library.reservation.intent.LibraryReservationRegistrationResult;
import com.ssuai.domain.library.reservation.intent.LibraryReservationWaitRequest;

@Component
public class LibraryWaitMcpTool {

    // A wait is same-day by nature; an unbounded value used to register intents that lived for months.
    private static final int MAX_EXPIRES_IN_MINUTES = 24 * 60;

    private static final Logger log = LoggerFactory.getLogger(LibraryWaitMcpTool.class);

    private final LibraryReservationIntentTransactions transactions;
    private final LibraryReservationPreferenceNormalizer preferenceNormalizer;
    private final McpAuthHelper authHelper;

    public LibraryWaitMcpTool(
            LibraryReservationIntentTransactions transactions,
            LibraryReservationPreferenceNormalizer preferenceNormalizer,
            McpAuthHelper authHelper) {
        this.transactions = transactions;
        this.preferenceNormalizer = preferenceNormalizer;
        this.authHelper = authHelper;
    }

    @Tool(
            name = "wait_for_library_seat",
            description = "숭실대학교 중앙도서관 좌석에 대한 백그라운드 대기 intent를 등록합니다. "
                    + "이 호출 자체가 사용자의 동의이며, 등록 후 조건에 맞는 좌석이 나오면 "
                    + "서버 워커가 이후 confirm_action 호출 없이 자동으로 예약할 수 있습니다. "
                    + "mcp_session_id 필요(LIBRARY 로그인)."
    )
    public McpPrivateToolResponse<String> waitForLibrarySeat(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id,
            @ToolParam(required = false, description = "선호 층: B1, 2, 5, 6, 2F, 5F, 6F 중 하나.")
            String floor,
            @ToolParam(required = false, description = "선호 Pyxis room ID. JSON 배열 또는 CSV 형식, 예: [57,58] 또는 57,58. "
                    + "대학원열람실(58)은 대학원생 전용이라 여기에 넣지 않으면 제외됩니다.")
            String room_ids,
            @ToolParam(required = false, description = "필수 속성. JSON 객체/배열 또는 CSV 형식: window,outlet,standing,edge,quiet,nearEntrance.")
            String seat_attributes,
            @ToolParam(required = false, description = "가용 시 예약할 고정 Pyxis 좌석 ID.")
            String target_seat_id,
            @ToolParam(required = false, description = "대기 만료 시간(분). 기본 120분, 최대 1440분(24시간).")
            Integer expires_in_minutes
    ) {
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LIBRARY)
                .map(principal -> register(principal.sessionId(), principal.providerSessionKey(),
                        floor, room_ids, seat_attributes, target_seat_id, expires_in_minutes))
                .orElseGet(() -> {
                    log.debug("wait_for_library_seat: LIBRARY not linked, returning AUTH_REQUIRED");
                    return authHelper.<String>buildAuthRequired(mcp_session_id, McpProviderType.LIBRARY);
                });
    }

    @Tool(
            name = "get_library_wait_status",
            description = "도서관 좌석 대기/예약 intent 상태를 조회합니다. "
                    + "intent_id를 생략하면 가장 최근 intent를 반환합니다(대기 intent가 하나뿐인 일반적인 경우에 사용). "
                    + "confirm_action으로 접수된 좌석 예약처럼 여러 intent가 동시에 진행 중일 수 있는 경우, "
                    + "confirm_action 응답에 포함된 intentId를 intent_id로 지정해 특정 intent의 결과를 확인하세요. "
                    + "mcp_session_id 필요(LIBRARY 로그인)."
    )
    public McpPrivateToolResponse<String> getLibraryWaitStatus(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id,
            @ToolParam(required = false,
                    description = "조회할 특정 intent ID (confirm_action/wait_for_library_seat 응답의 intentId). "
                            + "생략하면 가장 최근 intent를 반환합니다.")
            Long intent_id
    ) {
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LIBRARY)
                .map(principal -> {
                    Optional<LibraryReservationIntentView> found = intent_id != null
                            ? findByIdOwnedBySession(
                                    intent_id, principal.sessionId(), principal.providerSessionKey())
                            : transactions.latestForMcpSession(
                                    principal.sessionId(), principal.providerSessionKey());
                    if (found.isEmpty()) {
                        return McpPrivateToolResponse.outcome(
                                "NO_PENDING_ACTION", principal.sessionId(), McpProviderType.LIBRARY.name(),
                                "No library seat wait intent exists.",
                                "조회할 좌석 대기 요청이 없어요.",
                                "NO_PENDING_ACTION. The intent does not exist or is not owned by this session.", false);
                    }
                    return McpPrivateToolResponse.ok(principal.sessionId(), McpProviderType.LIBRARY.name(),
                            statusMessage(found.get()));
                })
                .orElseGet(() -> {
                    log.debug("get_library_wait_status: LIBRARY not linked, returning AUTH_REQUIRED");
                    return authHelper.<String>buildAuthRequired(mcp_session_id, McpProviderType.LIBRARY);
                });
    }

    /**
     * IDOR guard for explicit intent_id lookups (mirrors the SSE subscribe endpoint's ownership
     * check): a guessable/sequential intentId must not let one session read another session's
     * reservation outcome. Not-found and not-owned both resolve to empty so the caller cannot
     * distinguish "unknown id" from "someone else's id".
     */
    private Optional<LibraryReservationIntentView> findByIdOwnedBySession(
            Long intentId, String ownerMcpSessionId, String sessionKey) {
        if (!transactions.isOwnedByMcpSession(intentId, ownerMcpSessionId, sessionKey)) {
            return Optional.empty();
        }
        return transactions.findById(intentId);
    }

    @Tool(
            name = "cancel_library_wait",
            description = "아직 예약이 시작되지 않은 활성 도서관 좌석 대기 intent를 취소합니다. "
                    + "mcp_session_id 필요(LIBRARY 로그인)."
    )
    public McpPrivateToolResponse<String> cancelLibraryWait(
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id
    ) {
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LIBRARY)
                .map(principal -> {
                    Optional<LibraryReservationIntentView> cancelled = transactions.cancelActiveForMcp(
                            principal.sessionId(), principal.providerSessionKey());
                    if (cancelled.isEmpty()) {
                        return McpPrivateToolResponse.outcome(
                                "NO_PENDING_ACTION", principal.sessionId(), McpProviderType.LIBRARY.name(),
                                "No active library seat wait intent exists.",
                                "취소할 활성 좌석 대기 요청이 없어요.",
                                "NO_PENDING_ACTION. No cancellable library wait intent belongs to this session.", false);
                    }
                    return McpPrivateToolResponse.ok(principal.sessionId(), McpProviderType.LIBRARY.name(),
                            cancelMessage(cancelled.get()));
                })
                .orElseGet(() -> {
                    log.debug("cancel_library_wait: LIBRARY not linked, returning AUTH_REQUIRED");
                    return authHelper.<String>buildAuthRequired(mcp_session_id, McpProviderType.LIBRARY);
                });
    }

    private McpPrivateToolResponse<String> register(
            String mcpSessionId,
            String sessionKey,
            String floor,
            String roomIds,
            String seatAttributes,
            String targetSeatId,
            Integer expiresInMinutes) {
        LibraryReservationWaitRequest request = new LibraryReservationWaitRequest(
                preferenceNormalizer.normalizeFloor(floor),
                preferenceNormalizer.normalizeRoomIds(roomIds),
                preferenceNormalizer.normalizeSeatAttributes(seatAttributes),
                parseSeatId(targetSeatId),
                parseExpiry(expiresInMinutes));
        LibraryReservationRegistrationResult result = transactions.registerWaitForMcp(
                mcpSessionId, sessionKey, request);
        String prefix = result.newlyCreated()
                ? "Library seat wait registered. "
                : "An active library seat wait already exists; returning it. ";
        return McpPrivateToolResponse.ok(mcpSessionId, McpProviderType.LIBRARY.name(),
                prefix + statusMessage(result.intent())
                + " After registration, a worker may autonomously reserve a matching seat when one opens.");
    }

    private String statusMessage(LibraryReservationIntentView view) {
        return "intentId=%d, status=%s, attempts=%d, targetSeatId=%s, nextAttemptAt=%s, expiresAt=%s, completedAt=%s, outcome=%s, message=%s. Next action: %s"
                .formatted(
                        view.intentId(),
                        view.status(),
                        view.attemptCount(),
                        view.targetSeatId() == null ? "ANY" : view.targetSeatId(),
                        view.nextAttemptAt(),
                        view.expiresAt(),
                        view.completedAt(),
                        view.outcomeCode(),
                        view.outcomeMessage(),
                        nextAction(view.status()));
    }

    /** What the caller should do next; a finished intent is not polled again. */
    static String nextAction(LibraryReservationIntentStatus status) {
        return switch (status) {
            case REQUESTED, WAITING_FOR_SEAT, RESERVING ->
                    "use get_library_wait_status to poll, or cancel_library_wait before reservation starts.";
            case SUCCEEDED -> "none; the seat is reserved. get_my_library_seat shows it.";
            case FAILED_RACE -> "this seat could not be reserved: someone else took it first, or its room is "
                    + "not taking reservations now. Tell the user the seat is gone (자리가 이미 배정됐어요) and "
                    + "pick another seat with recommend_library_seats or get_room_available_seats, then prepare "
                    + "it again; do not retry the same seat.";
            case FAILED_AUTH -> "the library connection expired; the user must reconnect the library.";
            case FAILED_UPSTREAM -> "the library system did not answer; try again shortly.";
            case CANCELLED, EXPIRED -> "none; register a new wait if the user still wants a seat.";
        };
    }

    private String cancelMessage(LibraryReservationIntentView view) {
        if ("RESERVING".equals(view.status().name())) {
            return "intentId=%d is already RESERVING and cannot be cancelled safely. Use get_library_wait_status."
                    .formatted(view.intentId());
        }
        return "Library wait updated. " + statusMessage(view);
    }

    static Long parseSeatId(String targetSeatId) {
        if (targetSeatId == null || targetSeatId.isBlank()) {
            return null;
        }
        long seatId;
        try {
            seatId = Long.parseLong(targetSeatId.trim());
        } catch (NumberFormatException exception) {
            throw new IllegalArgumentException("target_seat_id must be a number.");
        }
        if (seatId <= 0) {
            throw new IllegalArgumentException("target_seat_id must be a positive number.");
        }
        return seatId;
    }

    private static Duration parseExpiry(Integer expiresInMinutes) {
        if (expiresInMinutes == null) {
            return null;
        }
        if (expiresInMinutes <= 0 || expiresInMinutes > MAX_EXPIRES_IN_MINUTES) {
            throw new IllegalArgumentException(
                    "expires_in_minutes: 1 이상 " + MAX_EXPIRES_IN_MINUTES + " 이하(최대 24시간)로 입력해 주세요.");
        }
        return Duration.ofMinutes(expiresInMinutes);
    }
}
