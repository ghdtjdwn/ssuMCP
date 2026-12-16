package com.ssuai.domain.mcp.tool;

import java.util.function.Supplier;

import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;

import com.ssuai.global.exception.ConnectorException;

final class ConnectorErrorMessages {

    private ConnectorErrorMessages() {
    }

    static String forResource(String resourceLabel, ConnectorException exception) {
        return switch (exception.getErrorCode()) {
            case CONNECTOR_TIMEOUT -> "외부 사이트 응답이 지연되어 " + resourceLabel
                    + " 정보를 가져오지 못했습니다. 잠시 후 다시 시도해 주세요.";
            case CONNECTOR_UNAVAILABLE -> "외부 사이트에 연결할 수 없어 " + resourceLabel
                    + " 정보를 가져오지 못했습니다.";
            case SOURCE_ACCESS_BLOCKED -> "제공처 사이트가 외부 서버의 접속을 차단하고 있어 " + resourceLabel
                    + " 정보를 제공하지 못하고 있습니다. 일시적인 장애가 아니므로 다시 시도하지 말고, 해당 사이트에서 직접 확인하도록 안내해 주세요.";
            case CONNECTOR_PARSE_ERROR -> "외부 사이트의 응답 구조가 변경되어 " + resourceLabel
                    + " 정보를 분석하지 못했습니다.";
            case UPSTREAM_RATE_LIMITED -> busy(resourceLabel);
            default -> "외부 사이트 호출 중 알 수 없는 오류로 " + resourceLabel
                    + " 정보를 가져오지 못했습니다.";
        };
    }

    static String busy(String resourceLabel) {
        return "요청이 몰려 " + resourceLabel + " 정보를 지금 가져오지 못했습니다. 잠시 후 다시 시도해 주세요.";
    }

    // Our own Pyxis limiter refusals carry English internal text; the tool error must stay Korean.
    static <T> T busyAsKorean(String resourceLabel, Supplier<T> call) {
        try {
            return call.get();
        } catch (RequestNotPermitted | BulkheadFullException | CallNotPermittedException exception) {
            throw new IllegalStateException(busy(resourceLabel), exception);
        }
    }
}
