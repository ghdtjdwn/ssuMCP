package com.ssuai.domain.library.recommendation;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/**
 * Guards the bundled seat catalog: an external id that appears twice (or lands in the wrong room's range)
 * silently redirects a reservation to another seat.
 */
class LibrarySeatCatalogIntegrityTests {

    private static final Pattern DECLARED_RANGE = Pattern.compile("^([A-Za-z]*)(\\d+)-\\1(\\d+)");

    private static List<LibrarySeatCatalogEntry> entries;
    private static List<LibrarySeatRoomCatalogEntry> rooms;

    @BeforeAll
    static void load() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        try (InputStream in = new ClassPathResource("library/seat-catalog.json").getInputStream()) {
            entries = mapper.readValue(in, new TypeReference<>() { });
        }
        try (InputStream in = new ClassPathResource("library/seat-room-catalog.json").getInputStream()) {
            rooms = mapper.readValue(in, new TypeReference<>() { });
        }
    }

    @Test
    void externalSeatIdsAreUniqueAcrossAllRooms() {
        Map<String, List<String>> byId = entries.stream().collect(Collectors.groupingBy(
                LibrarySeatCatalogEntry::externalSeatId,
                Collectors.mapping(e -> e.roomCode() + ":" + e.label(), Collectors.toList())));

        assertThat(byId.entrySet().stream().filter(e -> e.getValue().size() > 1).toList())
                .as("external seat ids shared by more than one catalog entry")
                .isEmpty();
    }

    @Test
    void roomCodeAndLabelAreUnique() {
        Set<String> seen = new HashSet<>();
        List<String> duplicates = entries.stream()
                .map(e -> e.roomCode() + ":" + e.label())
                .filter(key -> !seen.add(key))
                .toList();

        assertThat(duplicates).isEmpty();
    }

    @Test
    void entriesStayInsideTheDeclaredRoomRange() {
        Map<String, LibrarySeatRoomCatalogEntry> roomsByCode = rooms.stream()
                .collect(Collectors.toMap(LibrarySeatRoomCatalogEntry::roomCode, r -> r));

        for (LibrarySeatCatalogEntry entry : entries) {
            LibrarySeatRoomCatalogEntry room = roomsByCode.get(entry.roomCode());
            assertThat(room).as("room catalog entry for %s", entry.roomCode()).isNotNull();
            Matcher range = DECLARED_RANGE.matcher(room.seatIdPattern());
            assertThat(range.find()).as("declared range of %s", room.roomCode()).isTrue();
            String prefix = range.group(1);
            assertThat(entry.label()).as("label %s in %s", entry.label(), room.roomCode()).startsWith(prefix);
            int number = Integer.parseInt(entry.label().substring(prefix.length()));
            assertThat(number)
                    .as("label %s in %s declared %s", entry.label(), room.roomCode(), room.seatIdPattern())
                    .isBetween(Integer.parseInt(range.group(2)), Integer.parseInt(range.group(3)));
        }
    }
}
