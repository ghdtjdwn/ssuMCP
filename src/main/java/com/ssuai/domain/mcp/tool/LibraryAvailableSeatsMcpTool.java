package com.ssuai.domain.mcp.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;

import com.ssuai.domain.auth.mcp.McpProviderType;
import com.ssuai.domain.auth.mcp.dto.McpPrivateToolResponse;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsResponse;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService;
import com.ssuai.global.exception.ConnectorException;
import com.ssuai.global.exception.LibraryAuthRequiredException;

@Component
public class LibraryAvailableSeatsMcpTool {

    private static final Logger log = LoggerFactory.getLogger(LibraryAvailableSeatsMcpTool.class);

    private final LibraryAvailableSeatsService availableSeatsService;
    private final McpAuthHelper authHelper;

    public LibraryAvailableSeatsMcpTool(
            LibraryAvailableSeatsService availableSeatsService,
            McpAuthHelper authHelper
    ) {
        this.availableSeatsService = availableSeatsService;
        this.authHelper = authHelper;
    }

    @Tool(
            name = "get_library_available_seats",
            description = "숭실대학교 도서관 전체 열람실(7개)의 예약 가능 좌석을 실시간으로 조회합니다. "
                    + "열람실별로 이용 가능한 좌석 수, externalSeatId 목록, 좌석 번호 목록을 반환합니다. "
                    + "이석(away) 상태인 좌석(자리 비움, 곧 반납될 수 있음)도 함께 표시됩니다. "
                    + "externalSeatId는 prepare_reserve_library_seat 호출 시 사용합니다. "
                    + "compact=true이면 좌석 ID 배열을 생략하고, offset/limit(최대 200)으로 "
                    + "열람실별 배열 크기를 제한할 수 있습니다. truncated/hasMore 메타데이터를 확인하세요. "
                    + "전체 현황 파악 후 특정 열람실 세부 현황은 get_room_available_seats로 조회하세요. "
                    + "mcp_session_id 필요(LIBRARY 로그인)."
    )
    public McpPrivateToolResponse<LibraryAllAvailableSeatsResponse> getLibraryAvailableSeats(
            @ToolParam(required = false, description = "true이면 열람실별 좌석 ID/번호 배열을 생략합니다.")
            Boolean compact,
            @ToolParam(required = false, description = "열람실별 이용 가능 좌석 배열 시작 위치(0 이상).")
            Integer offset,
            @ToolParam(required = false, description = "열람실별 최대 반환 좌석 수(1~200).")
            Integer limit,
            @ToolParam(required = false, description = "선택 MCP session ID. 생략하면 현재 MCP transport에 안전하게 바인딩된 세션을 사용합니다.")
            String mcp_session_id
    ) {
        return authHelper.resolvePrincipal(mcp_session_id, McpProviderType.LIBRARY)
                .map(principal -> {
                    log.debug("get_library_available_seats: fetching all rooms");
                    try {
                        LibraryAllAvailableSeatsResponse data =
                                availableSeatsService.getAllAvailableSeats(
                                        principal.providerSessionKey(), compact, offset, limit);
                        return McpPrivateToolResponse.<LibraryAllAvailableSeatsResponse>ok(
                                principal.sessionId(), McpProviderType.LIBRARY.name(), data);
                    } catch (LibraryAuthRequiredException exception) {
                        log.debug("get_library_available_seats: token expired");
                        return authHelper.<LibraryAllAvailableSeatsResponse>buildLibraryReauthRequired(mcp_session_id);
                    } catch (ConnectorException exception) {
                        throw new IllegalStateException(
                                ConnectorErrorMessages.forResource("도서관 좌석", exception), exception);
                    } catch (RequestNotPermitted | BulkheadFullException exception) {
                        throw new IllegalStateException(ConnectorErrorMessages.busy("도서관 좌석"), exception);
                    }
                })
                .orElseGet(() -> {
                    log.debug("get_library_available_seats: LIBRARY not linked");
                    return authHelper.<LibraryAllAvailableSeatsResponse>buildAuthRequired(
                            mcp_session_id, McpProviderType.LIBRARY);
                });
    }

    /** Backward-compatible direct Java entry point. */
    public McpPrivateToolResponse<LibraryAllAvailableSeatsResponse> getLibraryAvailableSeats(
            String mcpSessionId) {
        return getLibraryAvailableSeats(false, 0, null, mcpSessionId);
    }
}
