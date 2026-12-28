package com.ssuai.domain.library.reservation.intent;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Component;

import com.ssuai.domain.library.connector.LibrarySeatConnector;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsResponse;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsRoomSummary;
import com.ssuai.domain.library.dto.LibraryFloor;
import com.ssuai.domain.library.dto.PyxisSeatInfo;
import com.ssuai.domain.library.recommendation.LibrarySeatCatalogEntry;
import com.ssuai.domain.library.recommendation.LibrarySeatCatalogService;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService;

@Component
public class LibraryReservationSeatSelector {

    private static final Logger log = LoggerFactory.getLogger(LibraryReservationSeatSelector.class);
    // The worker polls every second; the room list changes only at opening and closing hours.
    private static final Duration ROOM_LIST_TTL = Duration.ofMinutes(1);

    private final LibraryAvailableSeatsService availableSeatsService;
    private final LibrarySeatConnector seatConnector;
    private final LibrarySeatCatalogService catalogService;
    private final LibraryReservationPreferenceNormalizer preferenceNormalizer;
    private final Clock clock;
    private volatile ClosedRooms closedRooms;

    @Autowired
    public LibraryReservationSeatSelector(
            LibraryAvailableSeatsService availableSeatsService,
            LibrarySeatConnector seatConnector,
            LibrarySeatCatalogService catalogService,
            LibraryReservationPreferenceNormalizer preferenceNormalizer) {
        this(availableSeatsService, seatConnector, catalogService, preferenceNormalizer, Clock.systemUTC());
    }

    LibraryReservationSeatSelector(
            LibraryAvailableSeatsService availableSeatsService,
            LibrarySeatConnector seatConnector,
            LibrarySeatCatalogService catalogService,
            LibraryReservationPreferenceNormalizer preferenceNormalizer,
            Clock clock) {
        this.availableSeatsService = availableSeatsService;
        this.seatConnector = seatConnector;
        this.catalogService = catalogService;
        this.preferenceNormalizer = preferenceNormalizer;
        this.clock = clock;
    }

    public Optional<LibraryReservationSeatSelection> findAvailableSeat(LibraryReservationIntent intent) {
        return findAvailableSeat(intent, Set.of());
    }

    /**
     * A seat for a wait, outside {@code excludedRoomIds} (rooms that refused this wait as out of
     * hours) and outside rooms the public list marks as not taking reservations. Empty, so the
     * caller writes nothing this tick, when that list cannot be read.
     */
    public Optional<LibraryReservationSeatSelection> findAvailableSeat(
            LibraryReservationIntent intent, Set<Integer> excludedRoomIds) {
        Optional<Set<Integer>> closed = closedRoomIds();
        if (closed.isEmpty()) {
            return Optional.empty();
        }
        LibraryAllAvailableSeatsResponse availability =
                availableSeatsService.getAllAvailableSeats(intent.getSessionKey());
        Set<Integer> roomIds = preferenceNormalizer.parseRoomIds(intent.getPreferredRoomIds());
        Set<String> attributes = preferenceNormalizer.parseAttributeTags(intent.getSeatAttributes());
        Integer floor = parseFloor(intent.getPreferredFloor());
        Long targetSeatId = intent.getTargetSeatId();

        for (LibraryAllAvailableSeatsRoomSummary room : availability.rooms()) {
            if (!roomIds.isEmpty() && !roomIds.contains(room.roomId())) {
                continue;
            }
            // Only a wait that names the graduate room or a seat may take a seat there.
            if (room.roomId() == LibraryAvailableSeatsService.GRADUATE_ROOM_ID
                    && roomIds.isEmpty() && targetSeatId == null) {
                continue;
            }
            // A closed room lists every seat as available; reserving there only fails. A room the
            // list does not mention (e.g. a room the catalog knows but the list omits) stays a candidate.
            if (closed.get().contains(room.roomId()) || excludedRoomIds.contains(room.roomId())) {
                continue;
            }
            for (Integer availableSeatId : room.availableExternalSeatIds()) {
                long seatId = availableSeatId.longValue();
                if (targetSeatId != null && seatId != targetSeatId) {
                    continue;
                }
                if (matchesCatalogFilters(seatId, room.roomId(), floor, attributes)) {
                    return Optional.of(new LibraryReservationSeatSelection(seatId, room.roomId()));
                }
            }
        }
        return Optional.empty();
    }

    /** Rooms listed as not taking reservations; empty Optional when the list could not be read. */
    private Optional<Set<Integer>> closedRoomIds() {
        Instant now = clock.instant();
        ClosedRooms cached = closedRooms;
        if (cached != null && cached.fetchedAt().plus(ROOM_LIST_TTL).isAfter(now)) {
            return cached.roomIds();
        }
        Optional<Set<Integer>> roomIds;
        try {
            roomIds = Optional.of(seatConnector.fetchClosedRoomIds(null));  // the room list is public
        } catch (RuntimeException exception) {
            // No write this minute: without the list a closed room looks fully available.
            log.warn("library room list unavailable: error={}", exception.getClass().getSimpleName());
            roomIds = Optional.empty();
        }
        closedRooms = new ClosedRooms(now, roomIds);
        return roomIds;
    }

    private record ClosedRooms(Instant fetchedAt, Optional<Set<Integer>> roomIds) {
    }

    /**
     * The room of a seat the user confirmed. The catalog answers without an upstream read; rooms
     * it has no seats for (B1 스터디존) are found in the live seat list, as at prepare time.
     */
    public Optional<LibraryReservationSeatSelection> selectionForTargetSeat(long targetSeatId, String sessionKey) {
        return catalogService.findRoomIdByExternalSeatId(Long.toString(targetSeatId))
                .or(() -> availableSeatsService.findSeat(targetSeatId, sessionKey, null)
                        .map(LibraryAvailableSeatsService.LiveSeatLocation::roomId))
                .map(roomId -> new LibraryReservationSeatSelection(targetSeatId, roomId));
    }

    public Optional<LibraryReservationSeatSelection> findFreshAvailableSeat(
            LibraryReservationIntent intent,
            LibraryReservationSeatSelection candidate,
            String pyxisAuthToken,
            Set<Long> excludedSeatIds) {
        List<PyxisSeatInfo> seats = seatConnector.fetchRoomSeats(candidate.roomId(), pyxisAuthToken);
        Set<Integer> roomIds = preferenceNormalizer.parseRoomIds(intent.getPreferredRoomIds());
        if (!roomIds.isEmpty() && !roomIds.contains(candidate.roomId())) {
            return Optional.empty();
        }
        Set<String> attributes = preferenceNormalizer.parseAttributeTags(intent.getSeatAttributes());
        Integer floor = parseFloor(intent.getPreferredFloor());
        Long targetSeatId = intent.getTargetSeatId();
        Set<Long> excluded = excludedSeatIds == null ? Set.of() : Set.copyOf(excludedSeatIds);

        if (!excluded.contains(candidate.seatId())
                && isFreshMatch(candidate.seatId(), candidate.roomId(), seats, floor, attributes)) {
            return Optional.of(candidate);
        }
        if (targetSeatId != null) {
            return Optional.empty();
        }
        for (PyxisSeatInfo seat : seats) {
            long seatId = seat.externalSeatId();
            if (excluded.contains(seatId) || seatId == candidate.seatId()) {
                continue;
            }
            if (isFreshMatch(seatId, candidate.roomId(), seats, floor, attributes)) {
                return Optional.of(new LibraryReservationSeatSelection(seatId, candidate.roomId()));
            }
        }
        return Optional.empty();
    }

    private boolean isFreshMatch(
            long externalSeatId,
            int roomId,
            List<PyxisSeatInfo> seats,
            Integer floor,
            Set<String> attributes) {
        return seats.stream()
                .anyMatch(seat -> seat.externalSeatId() == externalSeatId
                        && "available".equals(seat.status())
                        && matchesCatalogFilters(externalSeatId, roomId, floor, attributes));
    }

    private boolean matchesCatalogFilters(long externalSeatId, int roomId, Integer floor, Set<String> attributes) {
        // The floor comes from the room, so floors without a seat catalog (B1) still match.
        if (floor != null && !LibraryFloor.ofRoomId(roomId).map(f -> f.code() == floor).orElse(false)) {
            return false;
        }
        if (attributes.isEmpty()) {
            return true;
        }
        Optional<LibrarySeatCatalogEntry> entry =
                catalogService.findByExternalSeatId(Long.toString(externalSeatId), roomId);
        return entry.isPresent() && entry.get().attributes().tags().containsAll(attributes);
    }

    private static Integer parseFloor(String floor) {
        if (floor == null || floor.isBlank()) {
            return null;
        }
        return Integer.parseInt(floor);
    }
}
