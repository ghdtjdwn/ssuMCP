package com.ssuai.domain.library.reservation.intent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.library.connector.LibrarySeatConnector;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsResponse;
import com.ssuai.domain.library.dto.LibraryAllAvailableSeatsRoomSummary;
import com.ssuai.domain.library.dto.PyxisSeatInfo;
import com.ssuai.domain.library.recommendation.LibrarySeatCatalogService;
import com.ssuai.domain.library.service.LibraryAvailableSeatsService;

class LibraryReservationSeatSelectorTests {

    private static final Instant NOW = Instant.parse("2026-07-10T00:00:00Z");
    private static final String SESSION_KEY = "session";
    private static final String TOKEN = "pyxis-token";
    private static final int ROOM_ID = 57;
    private static final long STALE_SEAT_ID = 3179L;
    private static final long REPLACEMENT_SEAT_ID = 3180L;

    private final LibraryAvailableSeatsService availableSeatsService = mock(LibraryAvailableSeatsService.class);
    private final LibrarySeatConnector seatConnector = mock(LibrarySeatConnector.class);
    private final LibrarySeatCatalogService catalogService = mock(LibrarySeatCatalogService.class);
    private final LibraryReservationSeatSelector selector = new LibraryReservationSeatSelector(
            availableSeatsService,
            seatConnector,
            catalogService,
            new LibraryReservationPreferenceNormalizer());

    @Test
    void cachedSelectionCarriesRoomId() {
        when(availableSeatsService.getAllAvailableSeats(SESSION_KEY))
                .thenReturn(new LibraryAllAvailableSeatsResponse(
                        1,
                        0,
                        NOW,
                        List.of(new LibraryAllAvailableSeatsRoomSummary(
                                ROOM_ID,
                                "room",
                                2,
                                1,
                                0,
                                List.of((int) STALE_SEAT_ID),
                                List.of("74")))));

        Optional<LibraryReservationSeatSelection> selection = selector.findAvailableSeat(broadIntent());

        assertThat(selection).contains(new LibraryReservationSeatSelection(STALE_SEAT_ID, ROOM_ID));
    }

    @Test
    void waitSkipsARoomListedAsClosedButKeepsUnlistedRooms() {
        int closedRoom = 60;  // 숭실멀티라운지: "사용할 수 없는 기간입니다", every seat listed as available
        int unlistedRoom = 15;  // the catalog's B1 room, which the public list does not mention
        when(availableSeatsService.getAllAvailableSeats(SESSION_KEY))
                .thenReturn(availability(
                        room(closedRoom, 5001),
                        room(unlistedRoom, 1501),
                        room(ROOM_ID, (int) STALE_SEAT_ID)));
        when(seatConnector.fetchClosedRoomIds(null)).thenReturn(Set.of(closedRoom));

        Optional<LibraryReservationSeatSelection> first = selector.findAvailableSeat(broadIntent());
        Optional<LibraryReservationSeatSelection> second = selector.findAvailableSeat(broadIntent());

        assertThat(first).contains(new LibraryReservationSeatSelection(1501, unlistedRoom));
        assertThat(second).isEqualTo(first);
        verify(seatConnector, times(1)).fetchClosedRoomIds(null);  // cached for a minute
    }

    @Test
    void roomsThisWaitFoundClosedAreSkipped() {
        when(availableSeatsService.getAllAvailableSeats(SESSION_KEY))
                .thenReturn(availability(room(15, 1501), room(ROOM_ID, (int) STALE_SEAT_ID)));

        assertThat(selector.findAvailableSeat(broadIntent(), Set.of(15)))
                .contains(new LibraryReservationSeatSelection(STALE_SEAT_ID, ROOM_ID));
    }

    @Test
    void noSeatIsChosenWhileTheRoomListCannotBeRead() {
        when(availableSeatsService.getAllAvailableSeats(SESSION_KEY))
                .thenReturn(availability(room(ROOM_ID, (int) STALE_SEAT_ID)));
        when(seatConnector.fetchClosedRoomIds(null)).thenThrow(new IllegalStateException("down"));

        // A closed room would look fully available without the list, so this tick writes nothing.
        assertThat(selector.findAvailableSeat(broadIntent())).isEmpty();
    }

    @Test
    void waitTakesTheGraduateRoomOnlyWhenTheWaitNamesItOrASeatInIt() {
        int graduateRoom = 58;
        when(availableSeatsService.getAllAvailableSeats(SESSION_KEY))
                .thenReturn(availability(room(graduateRoom, 5801)));
        LibraryReservationSeatSelection graduateSeat = new LibraryReservationSeatSelection(5801, graduateRoom);

        assertThat(selector.findAvailableSeat(broadIntent())).isEmpty();
        assertThat(selector.findAvailableSeat(intent("6", null, null))).isEmpty();
        assertThat(selector.findAvailableSeat(intent("6", "57,58", null))).contains(graduateSeat);
        assertThat(selector.findAvailableSeat(intent(null, null, 5801L))).contains(graduateSeat);
    }

    private static LibraryAllAvailableSeatsResponse availability(LibraryAllAvailableSeatsRoomSummary... rooms) {
        return new LibraryAllAvailableSeatsResponse(rooms.length, 0, NOW, List.of(rooms));
    }

    private static LibraryAllAvailableSeatsRoomSummary room(int roomId, int seatId) {
        return new LibraryAllAvailableSeatsRoomSummary(
                roomId, "room " + roomId, 1, 1, 0, List.of(seatId), List.of("1"));
    }

    @Test
    void freshReadReselectsFromRoomConnectorWhenCandidateGone() {
        when(seatConnector.fetchRoomSeats(ROOM_ID, TOKEN))
                .thenReturn(List.of(
                        seat(STALE_SEAT_ID, "occupied"),
                        seat(REPLACEMENT_SEAT_ID, "available")));

        Optional<LibraryReservationSeatSelection> selection = selector.findFreshAvailableSeat(
                broadIntent(),
                new LibraryReservationSeatSelection(STALE_SEAT_ID, ROOM_ID),
                TOKEN,
                Set.of());

        assertThat(selection).contains(new LibraryReservationSeatSelection(REPLACEMENT_SEAT_ID, ROOM_ID));
        verify(seatConnector).fetchRoomSeats(ROOM_ID, TOKEN);
        verifyNoInteractions(availableSeatsService);
    }

    @Test
    void targetSeatDoesNotRetargetToDifferentFreshSeat() {
        when(seatConnector.fetchRoomSeats(ROOM_ID, TOKEN))
                .thenReturn(List.of(
                        seat(STALE_SEAT_ID, "occupied"),
                        seat(REPLACEMENT_SEAT_ID, "available")));

        Optional<LibraryReservationSeatSelection> selection = selector.findFreshAvailableSeat(
                targetIntent(),
                new LibraryReservationSeatSelection(STALE_SEAT_ID, ROOM_ID),
                TOKEN,
                Set.of());

        assertThat(selection).isEmpty();
    }

    @Test
    void targetSeatSelectionUsesCatalogRoomLookup() {
        when(catalogService.findRoomIdByExternalSeatId(Long.toString(STALE_SEAT_ID)))
                .thenReturn(Optional.of(ROOM_ID));

        Optional<LibraryReservationSeatSelection> selection =
                selector.selectionForTargetSeat(STALE_SEAT_ID, SESSION_KEY);

        assertThat(selection).contains(new LibraryReservationSeatSelection(STALE_SEAT_ID, ROOM_ID));
        verifyNoInteractions(availableSeatsService);
    }

    @Test
    void targetSeatOutsideTheCatalogTakesItsRoomFromTheLiveSeatList() {
        long studyZoneSeatId = 3613L;  // 스터디존(B1): no seat catalog
        int studyZoneRoomId = 62;
        when(catalogService.findRoomIdByExternalSeatId(Long.toString(studyZoneSeatId)))
                .thenReturn(Optional.empty());
        when(availableSeatsService.findSeat(studyZoneSeatId, SESSION_KEY, null))
                .thenReturn(Optional.of(new LibraryAvailableSeatsService.LiveSeatLocation(
                        studyZoneRoomId, "스터디존(B1)", seat(studyZoneSeatId, "available"))));

        assertThat(selector.selectionForTargetSeat(studyZoneSeatId, SESSION_KEY))
                .contains(new LibraryReservationSeatSelection(studyZoneSeatId, studyZoneRoomId));
    }

    @Test
    void targetSeatInNeitherCatalogNorLiveListHasNoSelection() {
        when(catalogService.findRoomIdByExternalSeatId(Long.toString(STALE_SEAT_ID)))
                .thenReturn(Optional.empty());
        when(availableSeatsService.findSeat(STALE_SEAT_ID, SESSION_KEY, null)).thenReturn(Optional.empty());

        assertThat(selector.selectionForTargetSeat(STALE_SEAT_ID, SESSION_KEY)).isEmpty();
    }

    private static PyxisSeatInfo seat(long externalSeatId, String status) {
        return new PyxisSeatInfo((int) externalSeatId, Long.toString(externalSeatId), "general", status, 0, 0);
    }

    private static LibraryReservationIntent broadIntent() {
        return intent(null, null, null);
    }

    private static LibraryReservationIntent targetIntent() {
        return intent(null, null, STALE_SEAT_ID);
    }

    private static LibraryReservationIntent intent(String floor, String roomIds, Long targetSeatId) {
        return LibraryReservationIntent.requested(
                SESSION_KEY,
                SESSION_KEY,
                floor,
                roomIds,
                null,
                targetSeatId,
                NOW,
                NOW.plus(Duration.ofHours(2)));
    }
}
