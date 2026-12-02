package com.ssuai.domain.library.recommendation;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ByteArrayResource;

import com.ssuai.domain.library.dto.LibraryFloor;

class LibrarySeatCatalogServiceTests {

    private final LibrarySeatCatalogService catalogService = new LibrarySeatCatalogService();

    @Test
    void loadsSeatCatalogFromClasspath() {
        assertThat(catalogService.entriesFor(LibraryFloor.F2)).hasSize(342);
        assertThat(catalogService.entriesFor(LibraryFloor.F5)).hasSize(104);
        assertThat(catalogService.entriesFor(LibraryFloor.F6)).hasSize(308);
    }

    @Test
    void ordersSeatsByFloorRoomAndNaturalSeatId() {
        assertThat(catalogService.entriesFor(LibraryFloor.F2))
                .extracting(entry -> entry.roomCode() + ":" + entry.seatId())
                .startsWith("open-reading-2f:1", "open-reading-2f:2", "open-reading-2f:3")
                .containsSubsequence(
                        "open-reading-2f:231",
                        "open-reading-2f:232",
                        "soongsil-square-on:1",
                        "soongsil-square-on:2")
                .endsWith("soongsil-square-on:108", "soongsil-square-on:109", "soongsil-square-on:110");
        assertThat(catalogService.entriesFor(LibraryFloor.F5))
                .extracting(entry -> entry.roomCode() + ":" + entry.seatId())
                .containsSubsequence("recliner-5f:R1", "recliner-5f:R2", "recliner-5f:R6");
    }

    @Test
    void findsNumericSeatAndKeepsExternalSeatIdAsString() {
        LibrarySeatCatalogEntry seat = catalogService.find(LibraryFloor.F6, "245")
                .orElseThrow();

        assertThat(seat.roomCode()).isEqualTo("maru-reading");
        assertThat(seat.externalSeatId()).isEqualTo("3350");
        assertThat(seat.attributes().quiet()).isTrue();
        assertThat(seat.attributes().outlet()).isFalse();
    }

    @Test
    void maruCatalogIncludesTheFixtureVerified246thSeat() {
        LibrarySeatCatalogEntry seat = catalogService
                .find(LibraryFloor.F6, "maru-reading", "246")
                .orElseThrow();

        assertThat(seat.externalSeatId()).isEqualTo("3351");
        assertThat(seat.roomCode()).isEqualTo("maru-reading");
    }

    @Test
    void findsAlphaSeatIgnoringInputCase() {
        LibrarySeatCatalogEntry seat = catalogService.find(LibraryFloor.F5, "r4")
                .orElseThrow();

        assertThat(seat.roomCode()).isEqualTo("recliner-5f");
        assertThat(seat.externalSeatId()).isEqualTo("3355");
        assertThat(seat.seatType()).isEqualTo("recliner");
    }

    @Test
    void returnsEmptyWhenSeatIsNotCataloged() {
        assertThat(catalogService.find(LibraryFloor.F2, "999")).isEmpty();
    }

    @Test
    void roomScopedLookup_findsCorrectRoom() {
        assertThat(catalogService.findByExternalSeatId("864", 53))
                .hasValueSatisfying(entry -> {
                    assertThat(entry.roomCode()).isEqualTo("soongsil-square-on");
                    assertThat(entry.seatId()).isEqualTo("1");
                });
        assertThat(catalogService.findByExternalSeatId("3423", 53)).isEmpty();
        assertThat(catalogService.findByExternalSeatId("3423", 60))
                .hasValueSatisfying(entry -> {
                    assertThat(entry.roomCode()).isEqualTo("multi-lounge-5f");
                    assertThat(entry.seatId()).isEqualTo("66");
                });
    }

    @Test
    void globalFallback_logsWarnOnAmbiguous() {
        String duplicated = """
                [
                  {"floor": 2, "roomCode": "open-reading-2f", "roomName": "a", "seatId": "1",
                   "externalSeatId": "7", "label": "1", "zone": "z", "seatType": "general", "audience": "all"},
                  {"floor": 2, "roomCode": "soongsil-square-on", "roomName": "b", "seatId": "1",
                   "externalSeatId": "7", "label": "1", "zone": "z", "seatType": "general", "audience": "all"}
                ]
                """;
        LibrarySeatCatalogService service = new LibrarySeatCatalogService(
                new ByteArrayResource(duplicated.getBytes(StandardCharsets.UTF_8)), new ObjectMapper());
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(LibrarySeatCatalogService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThat(service.findByExternalSeatId("7")).isPresent();

            assertThat(appender.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.WARN);
                        assertThat(event.getFormattedMessage())
                                .contains("Ambiguous externalSeatId 7")
                                .contains("2 rooms");
                    });
        } finally {
            logger.detachAppender(appender);
        }
    }
}
