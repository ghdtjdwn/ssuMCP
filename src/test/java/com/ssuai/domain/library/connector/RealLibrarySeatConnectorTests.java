package com.ssuai.domain.library.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.ssuai.domain.library.dto.LibraryFloor;
import com.ssuai.domain.library.dto.LibrarySeatStatusResponse;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibraryAuthRequiredException;
import com.ssuai.global.resilience.PyxisResilience;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class RealLibrarySeatConnectorTests {

    private static final String TOKEN = "stub-pyxis-auth-token";
    private static final String BASE_URL = "https://oasis.test.local";
    private static final String SEAT_ROOMS_URL =
            BASE_URL + "/pyxis-api/1/seat-rooms?smufMethodCode=PC&branchGroupId=1";

    private MockRestServiceServer server;
    private RealLibrarySeatConnector connector;

    @BeforeEach
    void setUp() {
        LibrarySeatProperties properties = new LibrarySeatProperties();
        properties.setBaseUrl(BASE_URL);
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        connector = new RealLibrarySeatConnector(
                properties, new ObjectMapper(), builder.build(),
                PyxisResilience.forTesting(new SimpleMeterRegistry()));
    }

    @Test
    void closedRoomsAreTheOnesListedAsNotChargeable() {
        // Recorded 2026-12-03 00:59 KST: 5F and 6F rooms were outside their reservable period
        // ("사용할 수 없는 기간입니다.", isChargeable=false) while listing every seat as available.
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(loadFixture("library/seat-rooms-outside-hours.json"),
                        MediaType.APPLICATION_JSON));

        assertThat(connector.fetchClosedRoomIds(null)).containsExactlyInAnyOrder(57, 58, 59, 60);
    }

    @Test
    void parsesFixtureForFloor2() {
        // 2층에는 숭실스퀘어ON(total=112, avail=110) + 오픈열람실(total=232, avail=231) 두 열람실
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Pyxis-Auth-Token", TOKEN))
                .andRespond(withSuccess(loadFixture("library/seat-rooms.json"),
                        MediaType.APPLICATION_JSON));

        LibrarySeatStatusResponse response = connector.fetchSeatStatus(LibraryFloor.F2, TOKEN);

        assertThat(response.floor()).isEqualTo(2);
        assertThat(response.totalSeats()).isEqualTo(354);       // 112 + 232 active + 10 inactive
        assertThat(response.physicalTotalSeats()).isEqualTo(354);
        assertThat(response.activeSeats()).isEqualTo(344);
        assertThat(response.availableSeats()).isEqualTo(341);   // 110 + 231
        assertThat(response.occupiedSeats()).isEqualTo(3);      // 2 + 1
        assertThat(response.reservedSeats()).isZero();          // upstream waiting
        assertThat(response.inactiveSeats()).isEqualTo(10);
        assertThat(response.outOfServiceSeats()).isEqualTo(10); // 10 + 0
        assertThat(response.availableSeats() + response.occupiedSeats()
                + response.awaySeats() + response.reservedSeats()
                + response.inactiveSeats() + response.otherSeats())
                .isEqualTo(response.physicalTotalSeats());
        assertThat(response.zones()).hasSize(2);
        assertThat(response.zones().get(0).label()).isEqualTo("숭실스퀘어ON(2F)");
        // room 53: avail=110, codes 1-110
        assertThat(response.zones().get(0).seatIds()).hasSize(110).contains("1", "55", "110");
        // room 54: avail=231, codes 1-232
        assertThat(response.zones().get(1).seatIds()).hasSize(232).contains("1", "100", "232");
        assertThat(response.zones()).allSatisfy(zone -> assertThat(zone.seats()).isEmpty());
        assertThat(response.fetchedAt()).isNotNull();
    }

    @Test
    void parsesFixtureForFloor5() {
        // 5층: 숭실멀티라운지(total=98) + 리클라이너(total=6)
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(loadFixture("library/seat-rooms.json"),
                        MediaType.APPLICATION_JSON));

        LibrarySeatStatusResponse response = connector.fetchSeatStatus(LibraryFloor.F5, TOKEN);

        assertThat(response.floor()).isEqualTo(5);
        assertThat(response.totalSeats()).isEqualTo(136);   // 104 active + 32 inactive
        assertThat(response.physicalTotalSeats()).isEqualTo(136);
        assertThat(response.activeSeats()).isEqualTo(104);
        assertThat(response.availableSeats()).isEqualTo(104); // 98 + 6
        assertThat(response.inactiveSeats()).isEqualTo(32);
        assertThat(response.zones()).hasSize(2);
    }

    @Test
    void throwsLibraryAuthRequiredOnNeedLogin() {
        String needLoginBody = """
                {"success":false,"code":"error.authentication.needLogin","message":"Please log in.","data":null}
                """;
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andRespond(withSuccess(needLoginBody, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .isInstanceOf(LibraryAuthRequiredException.class);
    }

    @Test
    void throwsConnectorParseExceptionOnSuccessFalseWithUnknownCode() {
        String body = """
                {"success":false,"code":"error.unknown","message":"Unknown.","data":null}
                """;
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .isInstanceOf(ConnectorParseException.class);
    }

    @Test
    void throwsConnectorParseExceptionOnEmptyBody() {
        server.expect(requestTo(SEAT_ROOMS_URL))
                .andRespond(withSuccess("", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .isInstanceOf(ConnectorParseException.class);
    }

    @Test
    void serverErrorMapsToConnectorUnavailable() {
        // Reads are retried (3 attempts) before the transient failure surfaces.
        server.expect(times(3), requestTo(SEAT_ROOMS_URL))
                .andRespond(withServerError());

        assertThatThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .isInstanceOf(ConnectorUnavailableException.class);
        server.verify();
    }

    @Test
    void ioExceptionMapsToConnectorTimeout() {
        server.expect(times(3), requestTo(SEAT_ROOMS_URL))
                .andRespond(withException(new IOException("connect timed out")));

        assertThatThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .isInstanceOf(ConnectorTimeoutException.class);
        server.verify();
    }

    @Test
    void rateLimitWithDeltaSecondsRetryAfterMapsToConnectorRateLimited() {
        server.expect(times(3), requestTo(SEAT_ROOMS_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, "2"));

        assertThatExceptionOfType(ConnectorRateLimitedException.class)
                .isThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .satisfies(exception -> assertThat(exception.getRetryAfter()).isEqualTo(Duration.ofSeconds(2)));
        server.verify();
    }

    @Test
    void rateLimitWithHttpDateRetryAfterMapsToPositiveDuration() {
        String retryAfter = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(30));
        server.expect(times(3), requestTo(SEAT_ROOMS_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, retryAfter));

        assertThatExceptionOfType(ConnectorRateLimitedException.class)
                .isThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .satisfies(exception -> assertThat(exception.getRetryAfter())
                        .isPositive()
                        .isLessThanOrEqualTo(Duration.ofSeconds(30)));
        server.verify();
    }

    @Test
    void rateLimitWithoutRetryAfterMapsToConnectorRateLimitedWithoutDuration() {
        server.expect(times(3), requestTo(SEAT_ROOMS_URL))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatExceptionOfType(ConnectorRateLimitedException.class)
                .isThrownBy(() -> connector.fetchSeatStatus(LibraryFloor.F2, TOKEN))
                .satisfies(exception -> assertThat(exception.getRetryAfter()).isNull());
        server.verify();
    }

    private String loadFixture(String classpath) {
        try {
            return new String(new ClassPathResource(classpath).getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
