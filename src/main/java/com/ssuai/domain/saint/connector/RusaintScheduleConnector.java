package com.ssuai.domain.saint.connector;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.saint.dto.ScheduleResponse;
import com.ssuai.global.exception.ConnectorParseException;

@Component
@ConditionalOnProperty(name = "ssuai.connector.saint-schedule", havingValue = "rusaint")
public class RusaintScheduleConnector implements SaintScheduleConnector {

    private final RusaintClient rusaintClient;

    public RusaintScheduleConnector(RusaintClient rusaintClient) {
        this.rusaintClient = rusaintClient;
    }

    @Override
    public ScheduleResponse fetchSchedule(String studentId, PortalCookies cookies) {
        return fetchSchedule(studentId, cookies, null, null);
    }

    @Override
    public ScheduleResponse fetchSchedule(String studentId, PortalCookies cookies, Integer year, Integer term) {
        try {
            RusaintSessionResult<ScheduleResponse> result = rusaintClient.fetchScheduleWithSession(
                    studentId, cookies.sessionJson(), year, term);
            cookies.refreshSessionJson(result.sessionJson());
            return result.value();
        } catch (RusaintClientException exception) {
            RuntimeException mapped = RusaintFailureClassifier.classify(exception, "schedule");
            // u-SAINT answers a seasonal term (2=summer, 4=winter) the student did not take with an
            // error page instead of an empty timetable, so "response structure changed" would mislead.
            if (mapped instanceof ConnectorParseException && term != null && (term == 2 || term == 4)) {
                throw new ConnectorParseException(year + "년 " + (term == 2 ? "여름" : "겨울")
                        + "학기 시간표를 u-SAINT에서 받지 못했습니다. 그 계절학기에 수강한 과목이 없으면 "
                        + "u-SAINT가 빈 시간표 대신 오류를 돌려줍니다. 수강했다면 잠시 후 다시 시도해 주세요.", exception);
            }
            throw mapped;
        }
    }
}
