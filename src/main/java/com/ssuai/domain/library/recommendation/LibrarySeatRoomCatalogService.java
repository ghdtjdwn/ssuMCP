package com.ssuai.domain.library.recommendation;

import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class LibrarySeatRoomCatalogService {

    private static final String DEFAULT_ROOM_CATALOG_PATH = "library/seat-room-catalog.json";

    private final List<LibrarySeatRoomCatalogEntry> rooms;

    public LibrarySeatRoomCatalogService() {
        this(new ClassPathResource(DEFAULT_ROOM_CATALOG_PATH), new ObjectMapper());
    }

    LibrarySeatRoomCatalogService(Resource roomCatalogResource, ObjectMapper objectMapper) {
        this.rooms = load(roomCatalogResource, objectMapper);
    }

    public LibrarySeatRoomCatalogResponse catalog(String floorCode, String roomCode, Boolean includeLayout) {
        return catalog(floorCode, roomCode, includeLayout, null);
    }

    public LibrarySeatRoomCatalogResponse catalog(
            String floorCode, String roomCode, Boolean includeLayout, Boolean debug) {
        requireKnownFloor(floorCode);
        requireKnownRoom(roomCode);
        boolean withLayout = Boolean.TRUE.equals(includeLayout);
        boolean withCaptureNotes = Boolean.TRUE.equals(debug);
        List<LibrarySeatRoomCatalogEntry> filtered = rooms.stream()
                .filter(room -> matchesFloor(room, floorCode))
                .filter(room -> matchesRoom(room, roomCode))
                .map(room -> withLayout ? room : room.withoutLayout())
                .map(room -> withCaptureNotes ? room : room.withoutCaptureNotes())
                .toList();

        return new LibrarySeatRoomCatalogResponse(
                filtered.size(),
                withLayout,
                "Curated static room-layout catalog; roomId is the canonical live Pyxis mapping. "
                        + "Use live availability before recommending or reserving a seat. "
                        + "B1 live availability is roomId=62 (스터디존), but preference recommendations exclude B1 "
                        + "until its per-seat attribute coverage is verified.",
                filtered);
    }

    public List<LibrarySeatRoomCatalogEntry> rooms() {
        return rooms;
    }

    private static List<LibrarySeatRoomCatalogEntry> load(Resource roomCatalogResource, ObjectMapper objectMapper) {
        try (InputStream input = roomCatalogResource.getInputStream()) {
            List<LibrarySeatRoomCatalogEntry> loaded =
                    objectMapper.readValue(input, new TypeReference<List<LibrarySeatRoomCatalogEntry>>() {});
            return loaded.stream()
                    .sorted(Comparator
                            .comparing(LibrarySeatRoomCatalogEntry::floorCode)
                            .thenComparing(LibrarySeatRoomCatalogEntry::roomCode))
                    .toList();
        } catch (IOException exception) {
            throw new IllegalStateException("Failed to load library seat room catalog", exception);
        }
    }

    private void requireKnownFloor(String floorCode) {
        if (floorCode == null || floorCode.isBlank()) {
            return;
        }
        List<String> known = rooms.stream().map(LibrarySeatRoomCatalogEntry::floorCode).distinct().toList();
        if (known.stream().noneMatch(code -> normalizeFloorCode(code).equals(normalizeFloorCode(floorCode)))) {
            throw new IllegalArgumentException(
                    "floor_code: 지원하지 않는 도서관 층입니다. 가능한 값: " + String.join(", ", known)
                            + ". 받은 값: '" + floorCode.strip() + "'.");
        }
    }

    private void requireKnownRoom(String roomCode) {
        if (roomCode == null || roomCode.isBlank()) {
            return;
        }
        String requested = roomCode.trim();
        boolean known = rooms.stream().anyMatch(room -> room.roomCode().equalsIgnoreCase(requested)
                || room.aliases().stream().anyMatch(alias -> alias.equalsIgnoreCase(requested)));
        if (!known) {
            throw new IllegalArgumentException(
                    "room_code: 지원하지 않는 열람실입니다. 가능한 값: "
                            + rooms.stream().map(LibrarySeatRoomCatalogEntry::roomCode).collect(
                                    java.util.stream.Collectors.joining(", "))
                            + ". 받은 값: '" + requested + "'.");
        }
    }

    private static boolean matchesFloor(LibrarySeatRoomCatalogEntry room, String floorCode) {
        if (floorCode == null || floorCode.isBlank()) {
            return true;
        }
        return normalizeFloorCode(room.floorCode()).equals(normalizeFloorCode(floorCode));
    }

    private static boolean matchesRoom(LibrarySeatRoomCatalogEntry room, String roomCode) {
        if (roomCode == null || roomCode.isBlank()) {
            return true;
        }
        String requested = roomCode.trim();
        return room.roomCode().equalsIgnoreCase(requested)
                || room.aliases().stream().anyMatch(alias -> alias.equalsIgnoreCase(requested));
    }

    private static String normalizeFloorCode(String value) {
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.equals("B1F")) {
            return "B1";
        }
        if (normalized.equals("2") || normalized.equals("5") || normalized.equals("6")) {
            return normalized + "F";
        }
        return normalized;
    }
}
