package com.ssuai.domain.library.dto;

import java.util.List;

public record LibrarySeatZone(
        String label,
        /** Legacy total alias; use {@link #physicalTotalSeats()}. */
        int total,
        int physicalTotalSeats,
        int activeSeats,
        int available,
        int occupiedSeats,
        int awaySeats,
        int reservedSeats,
        int inactiveSeats,
        int outOfServiceSeats,
        int otherSeats,
        List<String> seatIds,
        List<LibrarySeatItem> seats,
        /** Upstream notice when the room is not taking reservations (e.g. "사용할 수 없는 기간입니다."); null when open. */
        String unavailableMessage
) {

    public LibrarySeatZone {
        seatIds = seatIds == null ? List.of() : List.copyOf(seatIds);
        seats = seats == null ? List.of() : List.copyOf(seats);
    }

    public LibrarySeatZone(
            String label,
            int total,
            int physicalTotalSeats,
            int activeSeats,
            int available,
            int occupiedSeats,
            int awaySeats,
            int reservedSeats,
            int inactiveSeats,
            int outOfServiceSeats,
            int otherSeats,
            List<String> seatIds,
            List<LibrarySeatItem> seats) {
        this(label, total, physicalTotalSeats, activeSeats, available, occupiedSeats, awaySeats,
                reservedSeats, inactiveSeats, outOfServiceSeats, otherSeats, seatIds, seats, null);
    }

    public LibrarySeatZone(
            String label,
            int total,
            int available,
            List<String> seatIds,
            List<LibrarySeatItem> seats) {
        this(
                label,
                total,
                total,
                total,
                available,
                Math.max(0, total - available),
                0,
                0,
                0,
                0,
                0,
                seatIds,
                seats,
                null);
    }
}
