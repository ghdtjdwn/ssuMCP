package com.ssuai.domain.mcp.tool;

import java.util.Optional;

import com.ssuai.domain.library.recommendation.LibrarySeatCatalogService;
import com.ssuai.domain.library.reservation.LibraryPrepareResult;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService.LiveSeatLocation;

/**
 * Pyxis seat ids (externalSeatId, e.g. 3196) are not the seat numbers users see
 * on the floor (label, e.g. 91). User-facing messages must never present the id as a
 * "N번 좌석" number, and the room/label shown to the user must come from the live seat list:
 * the static catalog can go stale, and a preview that disagrees with the booking defeats
 * the human confirmation step.
 */
final class SeatDisplay {

    private static final int GRADUATE_ROOM_ID = 58;

    private SeatDisplay() {
    }

    /** Result of resolving a seat id against live data before a pending action is created. */
    record Resolution(LiveSeatLocation seat, LibraryPrepareResult rejection) {
        boolean ok() {
            return rejection == null;
        }
    }

    static Resolution resolveReservable(
            LibraryAvailableSeatsService availableSeatsService,
            LibrarySeatCatalogService catalogService,
            String sessionKey,
            long externalSeatId) {
        Integer hintRoomId = catalogService.findRoomIdByExternalSeatId(Long.toString(externalSeatId)).orElse(null);
        Optional<LiveSeatLocation> found = availableSeatsService.findSeat(externalSeatId, sessionKey, hintRoomId);
        if (found.isEmpty()) {
            return new Resolution(null, LibraryPrepareResult.seatNotFound(String.format(
                    "좌석ID %d에 해당하는 좌석을 도서관 실시간 좌석 목록에서 찾을 수 없어 예약을 준비하지 않았습니다. "
                            + "recommend_library_seats나 get_room_available_seats로 좌석 ID를 다시 확인하세요.",
                    externalSeatId)));
        }
        LiveSeatLocation seat = found.get();
        if (LibraryAvailableSeatsService.CLOSED_STATUS.equals(seat.seat().status())) {
            // A wait would never be served there: the selector skips rooms out of their period.
            return new Resolution(seat, LibraryPrepareResult.seatUnavailable(String.format(
                    "%s은(는) 열람실이 지금 예약을 받지 않는 기간이라 예약을 준비하지 않았습니다. "
                            + "다른 열람실의 좌석을 recommend_library_seats로 다시 고르세요.",
                    describe(seat))));
        }
        if (!"available".equals(seat.seat().status())) {
            return new Resolution(seat, LibraryPrepareResult.seatUnavailable(String.format(
                    "%s 지금 예약할 수 없어 예약을 준비하지 않았습니다(%s). "
                            + "다른 좌석을 고르거나, 자리가 나기를 기다리려면 wait_for_library_seat를 사용하세요.",
                    describe(seat), statusLabel(seat.seat().status()))));
        }
        return new Resolution(seat, null);
    }

    static String describe(LiveSeatLocation seat) {
        return String.format("%s %s번 좌석(좌석ID %d)",
                seat.roomName(), seat.seat().label(), seat.seat().externalSeatId());
    }

    static String graduateOnlyWarning(LiveSeatLocation seat) {
        if (seat.roomId() != GRADUATE_ROOM_ID) {
            return "";
        }
        return " 주의: 이 좌석은 대학원 전용 열람실입니다. 학부생은 이용 자격이 없을 수 있으니 확인 후 진행하세요.";
    }

    private static String statusLabel(String status) {
        return switch (status) {
            case "occupied" -> "사용 중";
            case "away" -> "이석 중";
            case "inactive" -> "이용 불가";
            default -> "상태: " + status;
        };
    }
}
