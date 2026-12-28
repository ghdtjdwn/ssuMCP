package com.ssuai.domain.lms.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAssignment;
import com.ssuai.global.exception.LmsApiException;

class RealLmsCanvasConnectorTests {

    private static final LmsCookies COOKIES = new LmsCookies("_normandy_session=abc; xn_api_token=tok");

    private MockWebServer server;
    private RealLmsCanvasConnector connector;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        LmsSsoProperties properties = new LmsSsoProperties();
        String base = server.url("/").toString();
        properties.setCanvasBaseUrl(base.substring(0, base.length() - 1));
        properties.setTimeout(Duration.ofSeconds(2));
        connector = new RealLmsCanvasConnector(properties, new ObjectMapper(), null, LmsUpstreamLimiter.unlimited());
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }

    @Test
    void assignmentsUseCookiesOnlyStripTheHijackingPrefixAndFollowTwoPagesAtMost() throws Exception {
        String next = server.url("/api/v1/courses/7/assignments?page=2").toString();
        String third = server.url("/api/v1/courses/7/assignments?page=3").toString();
        server.enqueue(json("while(1);[{\"id\":1,\"name\":\"과제1\",\"due_at\":\"2026-12-10T14:59:00Z\","
                + "\"points_possible\":10,\"submission_types\":[\"online_upload\"],\"description\":\"<p>x</p>\","
                + "\"attachments\":[{\"id\":5,\"display_name\":\"data.csv\",\"size\":20,\"content-type\":\"text/csv\","
                + "\"url\":\"https://canvas/files/5/download?verifier=SECRET\"}],"
                + "\"submission\":{\"workflow_state\":\"graded\",\"submitted_at\":\"2026-12-01T00:00:00Z\","
                + "\"score\":9.5,\"grade\":\"9.5\",\"attempt\":1,\"late\":false,\"missing\":false,"
                + "\"submission_comments\":[{\"comment\":\"교수 피드백\",\"author_name\":\"홍교수\"}]}}]")
                .setHeader("Link", "<" + next + ">; rel=\"next\""));
        server.enqueue(json("[{\"id\":2,\"name\":\"과제2\"}]").setHeader("Link", "<" + third + ">; rel=\"next\""));
        server.enqueue(json("[{\"id\":3,\"name\":\"과제3\"}]"));

        List<CanvasAssignment> assignments = connector.fetchAssignments(COOKIES, 7L);

        assertThat(assignments).extracting(CanvasAssignment::id).containsExactly(1L, 2L);
        CanvasAssignment first = assignments.get(0);
        assertThat(first.descriptionHtml()).isNull();
        assertThat(first.hasDescription()).isTrue();
        assertThat(first.attachments()).singleElement()
                .satisfies(file -> assertThat(file.toString()).doesNotContain("SECRET").doesNotContain("url"));
        assertThat(first.submission().score()).isEqualTo(9.5);
        assertThat(first.toString()).doesNotContain("교수 피드백").doesNotContain("홍교수");
        RecordedRequest request = server.takeRequest();
        assertThat(request.getPath()).startsWith("/api/v1/courses/7/assignments?include[]=submission");
        assertThat(request.getHeader("Authorization")).isNull();
        assertThat(request.getHeader("Cookie")).contains("_normandy_session=abc");
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void rejectionIsNotReportedAsAnExpiredLogin() {
        server.enqueue(new MockResponse().setResponseCode(401).setBody("{\"errors\":[]}"));
        server.enqueue(new MockResponse().setHeader("Content-Type", "text/html")
                .setBody("<html><body>로그인 login</body></html>"));

        assertThatThrownBy(() -> connector.fetchSyllabus(COOKIES, 7L)).isInstanceOf(LmsCanvasRejectedException.class);
        assertThatThrownBy(() -> connector.fetchSyllabus(COOKIES, 7L)).isInstanceOf(LmsCanvasRejectedException.class);
    }

    @Test
    void missingItemsAreNotFound() {
        server.enqueue(new MockResponse().setResponseCode(404).setBody("{}"));

        assertThatThrownBy(() -> connector.fetchAssignment(COOKIES, 7L, 9L))
                .isInstanceOfSatisfying(LmsApiException.class, e -> assertThat(e.getStatusCode()).isEqualTo(404));
    }

    @Test
    void oversizedResponsesAreNotReadIntoMemory() {
        server.enqueue(json("{\"syllabus_body\":\"" + "x".repeat((int) LmsCanvasConnector.MAX_RESPONSE_BYTES) + "\"}"));

        assertThatThrownBy(() -> connector.fetchSyllabus(COOKIES, 7L)).isInstanceOf(LmsResponseTooLargeException.class);
    }

    @Test
    void discussionTopicsThatAreNotAnnouncementsAreNotExposed() {
        server.enqueue(json("{\"id\":4,\"title\":\"토론\",\"is_announcement\":false,\"message\":\"<p>m</p>\"}"));

        assertThatThrownBy(() -> connector.fetchAnnouncement(COOKIES, 7L, 4L))
                .isInstanceOfSatisfying(LmsApiException.class, e -> assertThat(e.getStatusCode()).isEqualTo(404));
    }

    @Test
    void announcementsCarryTheirCourseFromTheContextCode() throws Exception {
        server.enqueue(json("[{\"id\":21,\"title\":\"휴강\",\"posted_at\":\"2026-12-01T00:00:00Z\","
                + "\"message\":\"<p>휴강입니다</p>\",\"context_code\":\"course_7\",\"author\":{\"display_name\":\"홍교수\"}}]"));

        var announcements = connector.fetchAnnouncements(COOKIES, List.of(7L, 8L), "2026-11-01", 10);

        assertThat(announcements).singleElement().satisfies(a -> {
            assertThat(a.courseId()).isEqualTo(7L);
            assertThat(a.toString()).doesNotContain("홍교수");
        });
        assertThat(server.takeRequest().getPath())
                .contains("context_codes[]=course_7").contains("context_codes[]=course_8").contains("start_date=2026-11-01")
                .contains("end_date=" + java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")).plusDays(1));
    }

    @Test
    void aKnownUserWithoutRightsToTheItemIsAnItemLevelRejection() {
        server.enqueue(new MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json")
                .setBody("{\"status\":\"unauthorized\",\"errors\":[{\"message\":\"user not authorized to perform that action\"}]}"));
        server.enqueue(new MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json")
                .setBody("{\"status\":\"unauthenticated\",\"errors\":[{\"message\":\"user authorization required\"}]}"));

        assertThatThrownBy(() -> connector.fetchAssignment(COOKIES, 7L, 9L))
                .isInstanceOfSatisfying(LmsCanvasRejectedException.class, e -> assertThat(e.itemLevel()).isTrue());
        assertThatThrownBy(() -> connector.fetchAssignment(COOKIES, 7L, 9L))
                .isInstanceOfSatisfying(LmsCanvasRejectedException.class, e -> assertThat(e.itemLevel()).isFalse());
    }

    @Test
    void theSessionCheckReadsOnlyTheStatusOfUsersSelf() throws Exception {
        server.enqueue(json("{\"id\":1,\"name\":\"학생\"}"));
        server.enqueue(new MockResponse().setResponseCode(401).setBody("{}"));

        assertThat(connector.sessionAccepted(COOKIES)).isTrue();
        assertThat(connector.sessionAccepted(COOKIES)).isFalse();
        assertThat(server.takeRequest().getPath()).isEqualTo("/api/v1/users/self");
    }
}
