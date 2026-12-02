package com.ssuai.domain.library.reservation;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ConnectorRateLimitedException;
import com.ssuai.global.exception.ConnectorTimeoutException;
import com.ssuai.global.exception.ConnectorUnavailableException;
import com.ssuai.global.exception.LibraryAuthRequiredException;
import com.ssuai.global.exception.LibrarySeatNotAvailableException;
import com.ssuai.global.exception.RetryAfter;
import com.ssuai.global.resilience.PyxisResilience;

@Component
@ConditionalOnProperty(name = "ssuai.connector.library-reservation", havingValue = "real")
public class RealLibraryReservationConnector implements LibraryReservationConnector {

    private static final Logger log = LoggerFactory.getLogger(RealLibraryReservationConnector.class);

    // Verified via DevTools on oasis.ssu.ac.kr (2026-06-06)
    private static final String CURRENT_CHARGE_PATH = "/pyxis-api/1/api/seat-charges";
    private static final String RESERVE_PATH = "/pyxis-api/1/api/seat-charges";
    private static final String DISCHARGE_PATH = "/pyxis-api/1/api/seat-discharges";
    private static final String CANCEL_RESERVATION_PATH_PREFIX = "/pyxis-api/1/api/seat-charges/";
    private static final String NO_RECORD_CODE = "success.noRecord";
    private static final String NEED_LOGIN_CODE = "error.authentication.needLogin";
    private static final String NOT_AVAILABLE_STATE_CODE = "warning.smuf.notAvailableState";

    private final LibraryReservationProperties properties;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final PyxisResilience pyxisResilience;

    public RealLibraryReservationConnector(
            LibraryReservationProperties properties,
            ObjectMapper objectMapper,
            @Qualifier("libraryReservationRestClient") RestClient restClient,
            PyxisResilience pyxisResilience
    ) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.restClient = restClient;
        this.pyxisResilience = pyxisResilience;
    }

    @Override
    public Optional<LibraryReservationResult> getCurrentCharge(String pyxisAuthToken) {
        String body = get(pyxisAuthToken, CURRENT_CHARGE_PATH, properties.getDischargeReferer());
        return parseCurrentChargeResponse(body);
    }

    @Override
    public LibraryReservationResult reserve(String pyxisAuthToken, LibraryReservationRequest request) {
        Map<String, Object> body = Map.of(
                "seatId", request.seatId(),
                "smufMethodCode", "PC"
        );
        String response = post(pyxisAuthToken, RESERVE_PATH, properties.getReferer(), body);
        return parseReserveResponse(response);
    }

    @Override
    public void discharge(String pyxisAuthToken, long chargeId) {
        Map<String, Object> body = Map.of(
                "seatCharge", chargeId,
                "smufMethodCode", "PC"
        );
        String response = post(pyxisAuthToken, DISCHARGE_PATH, properties.getDischargeReferer(), body);
        try {
            parseDischargeResponse(response);
        } catch (LibrarySeatNotAvailableException notCheckedIn) {
            // A charge the user has not checked in to cannot be "returned"; the library web app releases
            // it with a separate reservation-cancel call (verified in its client code, 2026-12-02).
            cancelReservation(pyxisAuthToken, chargeId);
        }
    }

    private void cancelReservation(String pyxisAuthToken, long chargeId) {
        String path = CANCEL_RESERVATION_PATH_PREFIX + chargeId + "?smufMethodCode=PC";
        String response = pyxisResilience.write(PyxisResilience.principalOf(pyxisAuthToken), () -> {
            try {
                return restClient.delete()
                        .uri(path)
                        .accept(MediaType.APPLICATION_JSON)
                        .header("Pyxis-Auth-Token", pyxisAuthToken != null ? pyxisAuthToken : "")
                        .header("Referer", properties.getDischargeReferer())
                        .header("Accept-Language", "ko")
                        .retrieve()
                        .body(String.class);
            } catch (ResourceAccessException exception) {
                log.warn("library reservation connector timeout/io: path={}", CANCEL_RESERVATION_PATH_PREFIX);
                throw new ConnectorTimeoutException(exception);
            } catch (RestClientResponseException exception) {
                HttpStatusCode status = exception.getStatusCode();
                log.warn("library reservation connector http error: path={} status={}",
                        CANCEL_RESERVATION_PATH_PREFIX, status.value());
                if (status.is5xxServerError()) {
                    throw new ConnectorUnavailableException(exception);
                }
                if (status.value() == 429) {
                    Duration retryAfter = RetryAfter.parse(exception.getResponseHeaders() != null
                            ? exception.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER) : null).orElse(null);
                    throw new ConnectorRateLimitedException(retryAfter, exception);
                }
                throw new ConnectorParseException(exception);
            }
        });
        JsonNode root = parseJson(response);
        if (!root.path("success").asBoolean(false)) {
            checkNeedLogin(root);
            String code = root.path("code").asText("");
            log.warn("library reservation cancel upstream returned success=false: code={}", code);
            // Keep the caller's existing "cannot release in this state" handling.
            throw new LibrarySeatNotAvailableException(code.isBlank() ? NOT_AVAILABLE_STATE_CODE : code);
        }
    }

    // Reads are idempotent → circuit breaker + retry.
    private String get(String pyxisAuthToken, String path, String referer) {
        return pyxisResilience.read(PyxisResilience.principalOf(pyxisAuthToken), () -> {
            try {
                return restClient.get()
                        .uri(path)
                        .accept(org.springframework.http.MediaType.APPLICATION_JSON)
                        .header("Pyxis-Auth-Token", pyxisAuthToken != null ? pyxisAuthToken : "")
                        .header("Referer", referer)
                        .header("Accept-Language", "ko")
                        .retrieve()
                        .body(String.class);
            } catch (ResourceAccessException exception) {
                log.warn("library reservation connector timeout/io: path={}", path);
                throw new ConnectorTimeoutException(exception);
            } catch (RestClientResponseException exception) {
                HttpStatusCode status = exception.getStatusCode();
                log.warn("library reservation connector http error: path={} status={}", path, status.value());
                if (status.is5xxServerError()) {
                    throw new ConnectorUnavailableException(exception);
                }
                if (status.value() == 429) {
                    Duration retryAfter = RetryAfter.parse(exception.getResponseHeaders() != null
                            ? exception.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER) : null).orElse(null);
                    throw new ConnectorRateLimitedException(retryAfter, exception);
                }
                throw new ConnectorParseException(exception);
            }
        });
    }

    // Writes (reserve/discharge) are NOT idempotent → circuit breaker only, never retried.
    private String post(String pyxisAuthToken, String path, String referer, Map<String, Object> body) {
        return pyxisResilience.write(PyxisResilience.principalOf(pyxisAuthToken), () -> {
            try {
                return restClient.post()
                        .uri(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .header("Pyxis-Auth-Token", pyxisAuthToken != null ? pyxisAuthToken : "")
                        .header("Referer", referer)
                        .header("Accept-Language", "ko")
                        .body(body)
                        .retrieve()
                        .body(String.class);
            } catch (ResourceAccessException exception) {
                log.warn("library reservation connector timeout/io: path={}", path);
                throw new ConnectorTimeoutException(exception);
            } catch (RestClientResponseException exception) {
                HttpStatusCode status = exception.getStatusCode();
                log.warn("library reservation connector http error: path={} status={}", path, status.value());
                if (status.is5xxServerError()) {
                    throw new ConnectorUnavailableException(exception);
                }
                if (status.value() == 429) {
                    Duration retryAfter = RetryAfter.parse(exception.getResponseHeaders() != null
                            ? exception.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER) : null).orElse(null);
                    throw new ConnectorRateLimitedException(retryAfter, exception);
                }
                throw new ConnectorParseException(exception);
            }
        });
    }

    private Optional<LibraryReservationResult> parseCurrentChargeResponse(String body) {
        JsonNode root = parseJson(body);
        if (!root.path("success").asBoolean(false)) {
            checkNeedLogin(root);
            throw new ConnectorParseException();
        }
        if (NO_RECORD_CODE.equals(root.path("code").asText(""))) {
            return Optional.empty();
        }
        JsonNode data = root.path("data");
        if (data.isMissingNode() || data.isNull()) {
            throw new ConnectorParseException();
        }
        // GET /pyxis-api/1/api/seat-charges wraps results: data.totalCount + data.list[{id,...}]
        JsonNode list = data.path("list");
        if (list.isArray()) {
            if (list.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(parseChargeData(list.get(0)));
        }
        return Optional.of(parseChargeData(data));
    }

    private LibraryReservationResult parseReserveResponse(String body) {
        JsonNode root = parseJson(body);
        if (!root.path("success").asBoolean(false)) {
            checkNeedLogin(root);
            String code = root.path("code").asText("");
            log.warn("library reservation upstream returned success=false: code={}", code);
            if (code.startsWith("warning.seat.") || code.startsWith("error.seat.")) {
                throw new LibrarySeatNotAvailableException(code);
            }
            throw new ConnectorParseException();
        }
        return parseChargeData(root.path("data"));
    }

    private static LibraryReservationResult parseChargeData(JsonNode data) {
        JsonNode chargeIdNode = data.path("id");
        if (!chargeIdNode.isIntegralNumber() || !chargeIdNode.canConvertToLong()
                || chargeIdNode.asLong() <= 0) {
            throw new ConnectorParseException();
        }
        long chargeId = chargeIdNode.asLong();
        Integer roomId = intOrNull(data.path("room").path("id"));
        String roomName = data.path("room").path("name").asText("");
        Long seatId = longOrNull(data.path("seat").path("id"));
        String seatCode = data.path("seat").path("code").asText("");
        String beginTime = data.path("beginTime").asText("");
        String endTime = data.path("endTime").asText("");
        return new LibraryReservationResult(chargeId, roomName, seatCode, beginTime, endTime, roomId, seatId);
    }

    private static Integer intOrNull(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() || !node.isNumber() ? null : node.asInt();
    }

    private static Long longOrNull(JsonNode node) {
        return node == null || node.isMissingNode() || node.isNull() || !node.isNumber() ? null : node.asLong();
    }

    private void parseDischargeResponse(String body) {
        JsonNode root = parseJson(body);
        if (!root.path("success").asBoolean(false)) {
            checkNeedLogin(root);
            String code = root.path("code").asText("");
            log.warn("library discharge upstream returned success=false: code={}", code);
            if (NOT_AVAILABLE_STATE_CODE.equals(code)) {
                throw new LibrarySeatNotAvailableException(code);
            }
            throw new ConnectorParseException();
        }
    }

    private JsonNode parseJson(String body) {
        if (body == null || body.isBlank()) {
            throw new ConnectorParseException();
        }
        try {
            return objectMapper.readTree(body);
        } catch (Exception exception) {
            throw new ConnectorParseException(exception);
        }
    }

    private void checkNeedLogin(JsonNode root) {
        if (NEED_LOGIN_CODE.equals(root.path("code").asText(""))) {
            log.info("library reservation upstream returned needLogin");
            throw new LibraryAuthRequiredException();
        }
    }
}
