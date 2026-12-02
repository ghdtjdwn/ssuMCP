package com.ssuai.domain.library.dto;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

public enum LibraryFloor {

    // Pyxis lists the basement study zone with floor=1; the API code stays -1 (B1) to match the catalog.
    B1(-1, "지하 1층", 1, List.of(62)),
    F2(2, "2층", 2, List.of(53, 54)),
    F5(5, "5층", 5, List.of(59, 60)),
    F6(6, "6층", 6, List.of(57, 58));

    private final int code;
    private final String displayLabel;
    private final int upstreamFloor;
    private final List<Integer> roomIds;

    LibraryFloor(int code, String displayLabel, int upstreamFloor, List<Integer> roomIds) {
        this.code = code;
        this.displayLabel = displayLabel;
        this.upstreamFloor = upstreamFloor;
        this.roomIds = roomIds;
    }

    /** The {@code floor} value the Pyxis seat-room list uses for this floor. */
    public int upstreamFloor() {
        return upstreamFloor;
    }

    /** Pyxis reading-room ids on this floor. */
    public List<Integer> roomIds() {
        return roomIds;
    }

    public static Optional<LibraryFloor> ofRoomId(int roomId) {
        return Arrays.stream(values())
                .filter(floor -> floor.roomIds.contains(roomId))
                .findFirst();
    }

    public int code() {
        return code;
    }

    public String displayLabel() {
        return displayLabel;
    }

    public static LibraryFloor fromCode(int code) {
        for (LibraryFloor floor : values()) {
            if (floor.code == code) {
                return floor;
            }
        }
        throw new IllegalArgumentException(
                "floor: 지원하지 않는 도서관 층입니다. 가능한 값: " + allowedCodes()
                        + ". 받은 값: " + code + ".");
    }

    private static String allowedCodes() {
        return Arrays.stream(values())
                .map(floor -> Integer.toString(floor.code))
                .collect(Collectors.joining(", "));
    }
}
