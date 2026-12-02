package com.ssuai.domain.saint.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.saint.dto.ChapelInfo;
import com.ssuai.domain.saint.dto.CourseScheduleEntry;
import com.ssuai.domain.saint.dto.GraduationStatus;
import com.ssuai.domain.saint.dto.MeetingSlot;
import com.ssuai.domain.saint.dto.ScheduleResponse;
import com.ssuai.domain.saint.dto.ScholarshipEntry;
import com.ssuai.domain.saint.dto.TermSchedule;
import com.ssuai.global.exception.ConnectorParseException;
import com.ssuai.global.exception.ErrorCode;
import com.ssuai.global.exception.SaintSessionExpiredException;

class RusaintScheduleConnectorTests {

    @Test
    void delegatesToRusaintClientWithStoredSessionJson() {
        StubRusaintClient client = new StubRusaintClient();
        RusaintScheduleConnector connector = new RusaintScheduleConnector(client);

        ScheduleResponse response = connector.fetchSchedule(
                "20221528",
                new PortalCookies("{\"session\":\"json\"}"));

        assertThat(client.scheduleStudentId).isEqualTo("20221528");
        assertThat(client.scheduleSessionJson).isEqualTo("{\"session\":\"json\"}");
        assertThat(response.currentYear()).isEqualTo(2026);
        assertThat(response.terms()).hasSize(1);
    }

    @Test
    void mapsRusaintFailureToSessionExpired() {
        StubRusaintClient client = new StubRusaintClient();
        client.failSchedule = true;
        RusaintScheduleConnector connector = new RusaintScheduleConnector(client);

        assertThatThrownBy(() -> connector.fetchSchedule(
                "20221528",
                new PortalCookies("{\"session\":\"stale\"}")))
                .isInstanceOf(SaintSessionExpiredException.class)
                .hasMessageContaining("upstream session expired at schedule");
    }

    @Test
    void explainsSeasonalTermFailureInsteadOfReportingAChangedResponse() {
        StubRusaintClient client = new StubRusaintClient();
        client.failMessage = "General";
        RusaintScheduleConnector connector = new RusaintScheduleConnector(client);
        PortalCookies cookies = new PortalCookies("{\"session\":\"json\"}");

        assertThatThrownBy(() -> connector.fetchSchedule("20221528", cookies, 2025, 2))
                .isInstanceOf(ConnectorParseException.class)
                .hasMessageContaining("2025년 여름학기")
                .hasMessageContaining("수강한 과목이 없으면");
        // A regular semester keeps the generic parse error.
        assertThatThrownBy(() -> connector.fetchSchedule("20221528", cookies, 2025, 1))
                .isInstanceOf(ConnectorParseException.class)
                .hasMessage(ErrorCode.CONNECTOR_PARSE_ERROR.getDefaultMessage());
    }

    private static final class StubRusaintClient implements RusaintClient {
        private boolean failSchedule;
        private String failMessage;
        private String scheduleStudentId;
        private String scheduleSessionJson;

        @Override
        public RusaintAuthenticatedSession authenticateWithToken(String studentId, String ssoToken) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduleResponse fetchSchedule(String studentId, String sessionJson) {
            if (failSchedule) {
                throw new RusaintClientException("session expired");
            }
            if (failMessage != null) {
                throw new RusaintClientException(failMessage);
            }
            scheduleStudentId = studentId;
            scheduleSessionJson = sessionJson;
            return new ScheduleResponse(
                    2022,
                    2026,
                    1,
                    List.of(new TermSchedule(2026, 1, List.of(
                            new CourseScheduleEntry("자료구조", "김교수", List.of(
                                    new MeetingSlot(1, "월", 3, "10:30-11:45", "정보과학관 30100")))))));
        }

        @Override
        public ScheduleResponse fetchSchedule(String studentId, String sessionJson, Integer year, Integer term) {
            if (year == null && term == null) {
                return fetchSchedule(studentId, sessionJson);
            }
            if (failMessage != null) {
                throw new RusaintClientException(failMessage);
            }
            throw new UnsupportedOperationException();
        }

        @Override
        public com.ssuai.domain.saint.dto.GradesResponse fetchGrades(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChapelInfo fetchChapelInfo(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ChapelInfo fetchChapelInfo(String studentId, String sessionJson, Integer year, String semester) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int countChapelPassedSemesters(String studentId, String sessionJson, int entryYear) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GraduationStatus fetchGraduationRequirements(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<ScholarshipEntry> fetchScholarships(String studentId, String sessionJson) {
            throw new UnsupportedOperationException();
        }
    }
}
