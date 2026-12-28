package com.ssuai.domain.library.service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.ssuai.domain.library.auth.LibrarySessionStore;
import com.ssuai.domain.library.connector.LibrarySeatConnector;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsResponse;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsRoomSummary;
import com.ssuai.domain.library.dto.LibraryRoomAvailableSeatsResponse;
import com.ssuai.domain.library.dto.PyxisSeatInfo;
import com.ssuai.global.exception.LibraryAuthRequiredException;

@Service
public class LibraryAvailableSeatsService {

    private static final Logger log = LoggerFactory.getLogger(LibraryAvailableSeatsService.class);

    static final List<Integer> ALL_ROOM_IDS = List.of(62, 53, 54, 57, 58, 59, 60);

    /** 대학원열람실(6F), for graduate students only. */
    public static final int GRADUATE_ROOM_ID = 58;

    private static final Map<Integer, String> ROOM_NAMES;
    static {
        Map<Integer, String> m = new LinkedHashMap<>();
        m.put(62, "스터디존(B1)");
        m.put(53, "숭실스퀘어ON(2F)");
        m.put(54, "오픈열람실(2F)");
        m.put(57, "마루열람실(6F)");
        m.put(GRADUATE_ROOM_ID, "대학원열람실(6F)");
        m.put(59, "리클라이너(5F)");
        m.put(60, "숭실멀티라운지(5F)");
        ROOM_NAMES = Collections.unmodifiableMap(m);
    }

    /** Seat status for every seat of a room the public list marks as not taking reservations. */
    public static final String CLOSED_STATUS = "closed";
    // The room list changes only at opening and closing hours.
    private static final Duration CLOSED_ROOMS_TTL = Duration.ofMinutes(1);

    private final LibraryRoomSeatCache roomSeatCache;
    private final LibrarySessionStore sessionStore;
    private final boolean authRequired;
    private final LibrarySeatConnector seatConnector;
    private volatile ClosedRooms closedRooms;

    public LibraryAvailableSeatsService(
            LibraryRoomSeatCache roomSeatCache,
            LibrarySessionStore sessionStore,
            String connectorMode
    ) {
        this(roomSeatCache, sessionStore, connectorMode, null);
    }

    @Autowired
    public LibraryAvailableSeatsService(
            LibraryRoomSeatCache roomSeatCache,
            LibrarySessionStore sessionStore,
            @Value("${ssuai.connector.library-seat:mock}") String connectorMode,
            LibrarySeatConnector seatConnector
    ) {
        this.roomSeatCache = roomSeatCache;
        this.sessionStore = sessionStore;
        this.authRequired = "real".equalsIgnoreCase(connectorMode);
        this.seatConnector = seatConnector;
    }

    /**
     * Live seats of a room. A closed room (e.g. 숭실멀티라운지 out of season) still lists every seat as
     * available and only fails at reservation, so its seats are reported as {@link #CLOSED_STATUS}.
     */
    private List<PyxisSeatInfo> seats(int roomId, String token) {
        return seats(roomId, token, closedRoomIds());
    }

    private List<PyxisSeatInfo> seats(int roomId, String token, Set<Integer> closedRoomIds) {
        List<PyxisSeatInfo> seats = roomSeatCache.get(roomId, token);
        if (!closedRoomIds.contains(roomId)) {
            return seats;
        }
        return seats.stream()
                .map(seat -> "available".equals(seat.status())
                        ? new PyxisSeatInfo(seat.externalSeatId(), seat.label(), seat.seatType(),
                                CLOSED_STATUS, seat.remainingTime(), seat.chargeTime())
                        : seat)
                .toList();
    }

    /** Fails open: when the room list cannot be read, no room is treated as closed. */
    private Set<Integer> closedRoomIds() {
        if (seatConnector == null) {
            return Set.of();
        }
        Instant now = Instant.now();
        ClosedRooms cached = closedRooms;
        if (cached != null && cached.fetchedAt().plus(CLOSED_ROOMS_TTL).isAfter(now)) {
            return cached.roomIds();
        }
        Set<Integer> roomIds;
        try {
            roomIds = seatConnector.fetchClosedRoomIds(null);  // the room list is public
        } catch (RuntimeException exception) {
            log.warn("library room list unavailable: error={}", exception.getClass().getSimpleName());
            roomIds = Set.of();
        }
        closedRooms = new ClosedRooms(now, roomIds);
        return roomIds;
    }

    private record ClosedRooms(Instant fetchedAt, Set<Integer> roomIds) {
    }

    public LibraryAllAvailableSeatsResponse getAllAvailableSeats(String sessionKey) {
        return getAllAvailableSeats(sessionKey, false, 0, null);
    }

    public LibraryAllAvailableSeatsResponse getAllAvailableSeats(
            String sessionKey, Boolean compact, Integer offset, Integer limit) {
        String token = resolveToken(sessionKey);
        SeatPage page = SeatPage.of(compact, offset, limit);

        // Fan out the 7 reading-room fetches concurrently: on a cold/expired cache
        // each is an independent upstream round-trip, so serial fetches paid ~7x
        // the latency. Virtual threads (Java 21) fit blocking I/O fan-out without a
        // shared pool to size or starve; the try-with-resources joins all tasks.
        // One room-list read for the whole fan-out, not one per room.
        Set<Integer> closedRoomIds = closedRoomIds();
        List<LibraryAllAvailableSeatsRoomSummary> rooms;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<LibraryAllAvailableSeatsRoomSummary>> futures = ALL_ROOM_IDS.stream()
                    .map(roomId -> CompletableFuture.supplyAsync(() -> {
                        log.debug("fetching per-seat data: roomId={}", roomId);
                        return toRoomSummary(roomId, seats(roomId, token, closedRoomIds), page);
                    }, executor))
                    .toList();
            try {
                rooms = futures.stream().map(CompletableFuture::join).toList();
            } catch (CompletionException e) {
                // Preserve the pre-fan-out contract: any room failure fails the whole
                // request, with the original exception (not the CompletionException wrapper).
                if (e.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                throw e;
            }
        }

        int totalAvailable = rooms.stream()
                .mapToInt(LibraryAllAvailableSeatsRoomSummary::availableSeats).sum();
        int totalAway = rooms.stream()
                .mapToInt(LibraryAllAvailableSeatsRoomSummary::awaySeats).sum();
        return new LibraryAllAvailableSeatsResponse(
                totalAvailable,
                totalAway,
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::physicalTotalSeats).sum(),
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::activeSeats).sum(),
                totalAvailable,
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::occupiedSeats).sum(),
                totalAway,
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::reservedSeats).sum(),
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::inactiveSeats).sum(),
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::outOfServiceSeats).sum(),
                rooms.stream().mapToInt(LibraryAllAvailableSeatsRoomSummary::otherSeats).sum(),
                Instant.now(),
                rooms,
                page.compact(),
                page.offset(),
                page.limit(),
                rooms.stream().anyMatch(LibraryAllAvailableSeatsRoomSummary::truncated));
    }

    public LibraryRoomAvailableSeatsResponse getRoomAvailableSeats(int roomId, String sessionKey) {
        return getRoomAvailableSeats(roomId, sessionKey, false, 0, null);
    }

    public LibraryRoomAvailableSeatsResponse getRoomAvailableSeats(
            int roomId, String sessionKey, Boolean compact, Integer offset, Integer limit) {
        if (!ROOM_NAMES.containsKey(roomId)) {
            String allowed = ALL_ROOM_IDS.stream().map(String::valueOf).collect(Collectors.joining(", "));
            throw new IllegalArgumentException(
                    "지원하지 않는 열람실 ID: " + roomId + ". 가능한 값: " + allowed);
        }
        String token = resolveToken(sessionKey);
        SeatPage page = SeatPage.of(compact, offset, limit);
        log.debug("fetching per-seat data: roomId={}", roomId);
        List<PyxisSeatInfo> seats = seats(roomId, token);
        return toRoomDetailResponse(roomId, seats, page);
    }

    /** A seat located in the live per-seat list, with the room it was found in. */
    public record LiveSeatLocation(int roomId, String roomName, PyxisSeatInfo seat) {
    }

    /**
     * Finds a seat by its live external id. Looks in {@code hintRoomId} first (one cached room read in the
     * common case) and only falls back to the other rooms when the id is not there.
     */
    public Optional<LiveSeatLocation> findSeat(long externalSeatId, String sessionKey, Integer hintRoomId) {
        String token = resolveToken(sessionKey);
        Set<Integer> closedRoomIds = closedRoomIds();
        List<Integer> order = ALL_ROOM_IDS.stream()
                .sorted((a, b) -> Boolean.compare(!a.equals(hintRoomId), !b.equals(hintRoomId)))
                .toList();
        for (int roomId : order) {
            Optional<PyxisSeatInfo> seat = seats(roomId, token, closedRoomIds).stream()
                    .filter(candidate -> candidate.externalSeatId() == externalSeatId)
                    .findFirst();
            if (seat.isPresent()) {
                return Optional.of(new LiveSeatLocation(roomId, ROOM_NAMES.get(roomId), seat.get()));
            }
        }
        return Optional.empty();
    }

    private String resolveToken(String sessionKey) {
        if (!authRequired) {
            return null;
        }
        return sessionStore.token(sessionKey).orElseThrow(() -> {
            log.info("library available seats: no token for sessionKey={}",
                    LibrarySessionStore.fingerprint(sessionKey));
            return new LibraryAuthRequiredException();
        });
    }

    private LibraryAllAvailableSeatsRoomSummary toRoomSummary(
            int roomId, List<PyxisSeatInfo> seats, SeatPage page) {
        List<Integer> availableIds = seats.stream()
                .filter(s -> "available".equals(s.status()))
                .map(PyxisSeatInfo::externalSeatId)
                .toList();
        List<String> availableLabels = seats.stream()
                .filter(s -> "available".equals(s.status()))
                .map(PyxisSeatInfo::label)
                .toList();
        int awayCount = (int) seats.stream().filter(s -> "away".equals(s.status())).count();
        int occupiedCount = (int) seats.stream().filter(s -> "occupied".equals(s.status())).count();
        int reservedCount = (int) seats.stream().filter(s -> "reserved".equals(s.status())).count();
        int inactiveCount = (int) seats.stream().filter(s -> "inactive".equals(s.status())).count();
        int otherCount = Math.max(
                0,
                seats.size() - availableIds.size() - occupiedCount
                        - awayCount - reservedCount - inactiveCount);
        int activeCount = seats.size() - inactiveCount;
        int from = page.compact() ? availableIds.size() : Math.min(page.offset(), availableIds.size());
        int to = page.compact() ? availableIds.size() : page.endExclusive(from, availableIds.size());
        List<Integer> returnedIds = page.compact() ? List.of() : availableIds.subList(from, to);
        List<String> returnedLabels = page.compact() ? List.of() : availableLabels.subList(from, to);
        boolean truncated = page.compact() ? !availableIds.isEmpty()
                : from > 0 || to < availableIds.size();

        return new LibraryAllAvailableSeatsRoomSummary(
                roomId,
                ROOM_NAMES.get(roomId),
                seats.size(),
                seats.size(),
                activeCount,
                availableIds.size(),
                occupiedCount,
                awayCount,
                reservedCount,
                inactiveCount,
                inactiveCount,
                otherCount,
                returnedIds,
                returnedLabels,
                returnedIds.size(),
                page.offset(),
                page.limit(),
                truncated,
                to < availableIds.size()
        );
    }

    private LibraryRoomAvailableSeatsResponse toRoomDetailResponse(
            int roomId, List<PyxisSeatInfo> seats, SeatPage page) {
        int available = (int) seats.stream().filter(s -> "available".equals(s.status())).count();
        int occupied  = (int) seats.stream().filter(s -> "occupied".equals(s.status())).count();
        int away      = (int) seats.stream().filter(s -> "away".equals(s.status())).count();
        int inactive  = (int) seats.stream().filter(s -> "inactive".equals(s.status())).count();
        int reserved  = (int) seats.stream().filter(s -> "reserved".equals(s.status())).count();
        int other = Math.max(0, seats.size() - available - occupied - away - inactive - reserved);
        int from = page.compact() ? seats.size() : Math.min(page.offset(), seats.size());
        int to = page.compact() ? seats.size() : page.endExclusive(from, seats.size());
        List<PyxisSeatInfo> returned = page.compact() ? List.of() : seats.subList(from, to);
        boolean truncated = page.compact() ? !seats.isEmpty() : from > 0 || to < seats.size();

        return new LibraryRoomAvailableSeatsResponse(
                roomId,
                ROOM_NAMES.get(roomId),
                seats.size(),
                seats.size(),
                seats.size() - inactive,
                available,
                occupied,
                away,
                reserved,
                inactive,
                inactive,
                other,
                Instant.now(),
                returned,
                returned.size(),
                page.offset(),
                page.limit(),
                page.compact(),
                truncated,
                to < seats.size()
        );
    }

    private record SeatPage(boolean compact, int offset, Integer limit) {

        private static final int MAX_LIMIT = 200;

        static SeatPage of(Boolean compact, Integer offset, Integer limit) {
            int normalizedOffset = offset == null ? 0 : offset;
            if (normalizedOffset < 0) {
                throw new IllegalArgumentException("offset must be zero or greater");
            }
            if (limit != null && (limit < 1 || limit > MAX_LIMIT)) {
                throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
            }
            return new SeatPage(Boolean.TRUE.equals(compact), normalizedOffset, limit);
        }

        int endExclusive(int from, int size) {
            return limit == null ? size : Math.min(size, from + limit);
        }
    }
}
