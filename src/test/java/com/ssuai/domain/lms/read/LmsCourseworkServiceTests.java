package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.lms.LmsTestListings;
import com.ssuai.domain.lms.cache.LmsCacheProperties;
import com.ssuai.domain.lms.connector.LmsCanvasConnector;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAnnouncement;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAssignment;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasFile;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasSubmission;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasSyllabus;
import com.ssuai.domain.lms.connector.LmsCanvasRejectedException;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.connector.LmsResponseTooLargeException;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AssignmentsResponse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.CourseTextResponse;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.lms.read.LmsCourseworkException.Outcome;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;

class LmsCourseworkServiceTests {

    private static final String OWNER = "credential-a";
    private static final String OTHER = "credential-b";
    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");
    private static final LmsCourse DB = new LmsCourse(101L, "데이터베이스", "CSE301", 50L);
    private static final LmsCourse OS = new LmsCourse(102L, "운영체제", "CSE302", 50L);

    @TempDir
    Path dir;

    private final LmsSessionStore sessionStore = mock(LmsSessionStore.class);
    private final LmsAssignmentsService assignmentsService = mock(LmsAssignmentsService.class);
    private final LmsMaterialsConnector learningX = mock(LmsMaterialsConnector.class);
    private final LmsCanvasConnector canvas = mock(LmsCanvasConnector.class);
    private final LmsMaterialReadProperties readProperties = new LmsMaterialReadProperties();
    private LmsCourseworkService service;

    @BeforeEach
    void setUp() {
        readProperties.setCacheDir(dir.resolve("cache").toString());
        for (String owner : List.of(OWNER, OTHER)) {
            LmsProviderSession session = new LmsProviderSession(
                    "student-" + owner, new LmsCookies("c", owner, 1L), 1L, Instant.parse("2026-12-05T00:00:00Z"));
            when(sessionStore.session(owner)).thenReturn(Optional.of(session));
            when(sessionStore.withSession(eq(owner), any())).thenAnswer(invocation -> invocation
                    .<Function<LmsProviderSession, Object>>getArgument(1).apply(session));
            when(assignmentsService.fetchTerms(owner)).thenReturn(List.of(
                    new LmsTermItem(50L, "2026-2", "2026-09-01T00:00:00Z", "2026-12-20T00:00:00Z", true)));
        }
        when(learningX.fetchCourses(eq("student-" + OWNER), any(), eq(50L))).thenReturn(List.of(DB, OS));
        when(learningX.fetchCourses(eq("student-" + OTHER), any(), eq(50L))).thenReturn(List.of(OS));
        service = service(new LmsCacheProperties());
    }

    private LmsCourseworkService service(LmsCacheProperties ages) {
        LmsSsoProperties sso = new LmsSsoProperties();
        return new LmsCourseworkService(sessionStore, assignmentsService, LmsTestListings.uncached(learningX), canvas,
                learningX, readProperties, ages, sso,
                new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private static CanvasAssignment assignment(long id, long courseId, String due, String lock, String submittedAt) {
        return new CanvasAssignment(id, courseId, "과제" + id, due, null, lock, 10.0, List.of("online_upload"), false,
                null, true, null, List.of(), new CanvasSubmission(submittedAt == null ? "unsubmitted" : "submitted",
                        submittedAt, false, false, submittedAt == null ? null : 1, null, null));
    }

    @Test
    void upcomingAssignmentsAreThoseStillOpenAndNotHandedInSortedByDue() {
        when(canvas.fetchAssignments(any(), eq(DB.id()))).thenReturn(List.of(
                assignment(1, DB.id(), "2026-12-20T00:00:00Z", null, null),
                assignment(2, DB.id(), "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z", null),
                assignment(3, DB.id(), "2026-12-07T00:00:00Z", null, "2026-12-04T00:00:00Z")));
        when(canvas.fetchAssignments(any(), eq(OS.id()))).thenReturn(List.of(
                assignment(4, OS.id(), "2026-12-08T00:00:00Z", null, null)));

        AssignmentsResponse upcoming = service.listAssignments(OWNER, null, null, null, null);
        AssignmentsResponse all = service.listAssignments(OWNER, DB.id(), null, "all", null);

        assertThat(upcoming.assignments()).extracting(a -> a.assignmentId()).containsExactly(4L, 1L);
        assertThat(upcoming.assignments().get(0).courseName()).isEqualTo("운영체제");
        assertThat(all.assignments()).extracting(a -> a.assignmentId()).containsExactly(2L, 3L, 1L);
        assertThat(all.assignments().get(1).submission().submittedAt()).isEqualTo("2026-12-04T00:00:00Z");
    }

    @Test
    void longListsArePagedWithACursor() {
        List<CanvasAssignment> many = new ArrayList<>();
        for (int i = 1; i <= 35; i++) {
            many.add(assignment(i, DB.id(), String.format("2026-12-%02dT00:00:00Z", Math.min(28, i)), null, null));
        }
        when(canvas.fetchAssignments(any(), eq(DB.id()))).thenReturn(many);

        AssignmentsResponse first = service.listAssignments(OWNER, DB.id(), null, "all", null);
        AssignmentsResponse second = service.listAssignments(OWNER, DB.id(), null, "all", first.nextCursor());

        assertThat(first.assignments()).hasSize(30);
        assertThat(first.total()).isEqualTo(35);
        assertThat(second.assignments()).hasSize(5);
        assertThat(second.nextCursor()).isNull();
        verify(canvas, times(1)).fetchAssignments(any(), eq(DB.id())); // the second page came from the cache
    }

    @Test
    void aCourseOutsideTheCallersListIsNotFoundWithoutAskingCanvas() {
        assertThatThrownBy(() -> service.readSyllabus(OTHER, DB.id(), null, null, null))
                .satisfies(thrown -> assertThat(((LmsCourseworkException) thrown).outcome()).isEqualTo(Outcome.NOT_FOUND));
        verify(canvas, never()).fetchSyllabus(any(), anyLong());
    }

    @Test
    void canvasRejectingTheServerSessionIsReportedWithoutTouchingTheLogin() {
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenThrow(new LmsCanvasRejectedException());

        assertThatThrownBy(() -> service.readSyllabus(OWNER, DB.id(), null, null, null))
                .satisfies(thrown -> assertThat(((LmsCourseworkException) thrown).outcome())
                        .isEqualTo(Outcome.LMS_API_UNAVAILABLE));
        // the LearningX probe answered, so the login stays valid (an expired one is the next test)
        verify(learningX, times(2)).fetchCourses(eq("student-" + OWNER), any(), eq(50L));
    }

    @Test
    void canvasRejectionWithAnExpiredLoginIsAnExpiredLogin() {
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenThrow(new LmsCanvasRejectedException());
        service.listAssignments(OWNER, DB.id(), null, null, null); // listing cached while the login was alive
        when(learningX.fetchCourses(eq("student-" + OWNER), any(), eq(50L))).thenThrow(new LmsSessionExpiredException());

        assertThatThrownBy(() -> service.readSyllabus(OWNER, DB.id(), null, null, null))
                .isInstanceOf(LmsSessionExpiredException.class);
    }

    @Test
    void assignmentDescriptionIsTextPagedLikeMaterialsWithAttachmentsListedOnly() {
        StringBuilder html = new StringBuilder("<h2>요구사항</h2><ul>");
        for (int i = 0; i < 600; i++) {
            html.append("<li>항목 ").append(i).append(": 결과를 표로 정리 😀</li>");
        }
        html.append("</ul>");
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(11L))).thenReturn(new CanvasAssignment(
                11L, DB.id(), "보고서", "2026-12-20T00:00:00Z", null, null, 20.0, List.of("online_upload"), false, null,
                true, html.toString(), List.of(new CanvasFile(5L, "template.docx", 1024L, "application/msword")),
                new CanvasSubmission("unsubmitted", null, false, false, null, null, null)));
        String expected = HtmlText.toText(html.toString(), new LmsSsoProperties().getCanvasBaseUrl());

        StringBuilder joined = new StringBuilder();
        String cursor = null;
        CourseTextResponse page;
        do {
            page = service.readAssignment(OWNER, DB.id(), 11L, null, cursor, 1_000);
            assertThat(page.attachments()).singleElement().satisfies(a -> assertThat(a.name()).isEqualTo("template.docx"));
            assertThat(page.attachmentsNote()).contains("내려받지 않습니다");
            assertThat(page.assignment().pointsPossible()).isEqualTo(20.0);
            joined.append(page.text());
            cursor = page.nextCursor();
        } while (cursor != null);

        assertThat(joined.toString()).isEqualTo(expected);
        verify(canvas, times(1)).fetchAssignment(any(), eq(DB.id()), eq(11L));
    }

    @Test
    void lockedAssignmentShowsTheExplanationInsteadOfADescription() {
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(12L))).thenReturn(new CanvasAssignment(
                12L, DB.id(), "잠긴 과제", null, "2026-12-30T00:00:00Z", null, 5.0, List.of(), true,
                "이 과제는 12월 30일에 열립니다.", false, null, List.of(), null));

        CourseTextResponse page = service.readAssignment(OWNER, DB.id(), 12L, null, null, null);

        assertThat(page.textAvailable()).isFalse();
        assertThat(page.assignment().lockExplanation()).contains("12월 30일");
    }

    @Test
    void announcementsAreLimitedToTheCallersCoursesAndPreviewed() {
        when(canvas.fetchAnnouncements(any(), eq(List.of(OS.id())), eq("2026-11-05"), eq(10))).thenReturn(List.of(
                new CanvasAnnouncement(21L, OS.id(), "휴강", "2026-12-01T00:00:00Z",
                        "<p>" + "가".repeat(500) + "</p>", List.of(), false),
                new CanvasAnnouncement(22L, DB.id(), "남의 과목", "2026-12-01T00:00:00Z", "<p>x</p>", List.of(), false)));

        var response = service.listAnnouncements(OTHER, null, null, null, null);

        assertThat(response.announcements()).singleElement().satisfies(a -> {
            assertThat(a.courseName()).isEqualTo("운영체제");
            assertThat(a.preview()).hasSize(LmsCourseworkService.PREVIEW_CHARS);
            assertThat(a.previewTruncated()).isTrue();
        });
    }

    @Test
    void announcementArgumentsAreValidated() {
        assertThatThrownBy(() -> service.listAnnouncements(OWNER, null, null, 0, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("since_days");
        assertThatThrownBy(() -> service.listAnnouncements(OWNER, null, null, null, 21))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("limit");
        assertThatThrownBy(() -> service.listAssignments(OWNER, null, null, "late", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scope");
    }

    @Test
    void emptySyllabusIsOkWithoutText() {
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenReturn(new CanvasSyllabus(DB.id(), DB.name(), null));

        CourseTextResponse page = service.readSyllabus(OWNER, DB.id(), null, null, null);

        assertThat(page.textAvailable()).isFalse();
        assertThat(page.text()).isEmpty();
        assertThat(page.title()).contains("강의계획서");
    }

    @Test
    void missingItemsOversizedResponsesAndHiddenAssignmentPagesAreClearOutcomes() {
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(99L))).thenThrow(new LmsApiException("missing", 404));
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenThrow(new LmsResponseTooLargeException());
        when(canvas.fetchAssignments(any(), eq(DB.id()))).thenThrow(new LmsApiException("tab hidden", 404));
        when(canvas.fetchAssignments(any(), eq(OS.id()))).thenReturn(List.of());

        assertThatThrownBy(() -> service.readAssignment(OWNER, DB.id(), 99L, null, null, null))
                .satisfies(t -> assertThat(((LmsCourseworkException) t).outcome()).isEqualTo(Outcome.NOT_FOUND));
        assertThatThrownBy(() -> service.readSyllabus(OWNER, DB.id(), null, null, null))
                .satisfies(t -> assertThat(((LmsCourseworkException) t).outcome()).isEqualTo(Outcome.TOO_LARGE));
        assertThat(service.listAssignments(OWNER, null, null, null, null).unavailableCourseIds())
                .containsExactly(DB.id());
    }

    @Test
    void cachedTextIsNeverServedToAnotherOwner() {
        when(canvas.fetchSyllabus(any(), eq(OS.id()))).thenReturn(new CanvasSyllabus(OS.id(), OS.name(), "<p>계획</p>"));

        service.readSyllabus(OWNER, OS.id(), null, null, null);
        service.readSyllabus(OWNER, OS.id(), null, null, null);
        service.readSyllabus(OTHER, OS.id(), null, null, null);

        verify(canvas, times(2)).fetchSyllabus(any(), eq(OS.id()));
    }

    @Test
    void anItemCanvasHidesFromAKnownStudentIsNotFoundAndSkippedInLists() {
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(31L))).thenThrow(new LmsCanvasRejectedException(true));
        when(canvas.fetchAssignments(any(), eq(DB.id()))).thenThrow(new LmsCanvasRejectedException(true));
        when(canvas.fetchAssignments(any(), eq(OS.id()))).thenReturn(List.of(
                assignment(4, OS.id(), "2026-12-08T00:00:00Z", null, null)));
        when(canvas.sessionAccepted(any())).thenReturn(true);

        assertThatThrownBy(() -> service.readAssignment(OWNER, DB.id(), 31L, null, null, null))
                .satisfies(t -> assertThat(((LmsCourseworkException) t).outcome()).isEqualTo(Outcome.NOT_FOUND));
        AssignmentsResponse list = service.listAssignments(OWNER, null, null, null, null);
        assertThat(list.unavailableCourseIds()).containsExactly(DB.id());
        assertThat(list.assignments()).extracting(a -> a.assignmentId()).containsExactly(4L);
    }

    @Test
    void anItemLevelAnswerFromASessionCanvasNoLongerKnowsIsNotReportedAsAHiddenItem() {
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(31L))).thenThrow(new LmsCanvasRejectedException(true));
        when(canvas.sessionAccepted(any())).thenReturn(false);

        assertThatThrownBy(() -> service.readAssignment(OWNER, DB.id(), 31L, null, null, null))
                .satisfies(t -> assertThat(((LmsCourseworkException) t).outcome())
                        .isEqualTo(Outcome.LMS_API_UNAVAILABLE));
    }

    @Test
    void announcementBodiesAreNotKeptOnlyTheirPreviews() {
        when(canvas.fetchAnnouncements(any(), any(), any(), eq(10))).thenReturn(List.of(
                new CanvasAnnouncement(21L, OS.id(), "휴강", "2026-12-01T00:00:00Z",
                        "<p>" + "가".repeat(100_000) + "</p>", List.of(), false)));

        service.listAnnouncements(OTHER, null, null, null, null);
        var again = service.listAnnouncements(OTHER, null, null, null, null);

        assertThat(again.announcements()).singleElement()
                .satisfies(a -> assertThat(a.preview()).hasSize(LmsCourseworkService.PREVIEW_CHARS));
        verify(canvas, times(1)).fetchAnnouncements(any(), any(), any(), eq(10));
    }

    @Test
    void aCanvasSessionFromTheLoginThatCanvasNoLongerAcceptsAsksForANewLogin() {
        com.ssuai.domain.auth.lms.LmsCookieJar jar = com.ssuai.domain.auth.lms.LmsCookieJar.empty(
                List.of("https://canvas.ssu.ac.kr"));
        jar.applySetCookie(java.net.URI.create("https://canvas.ssu.ac.kr/"), "xn_api_token=t; Path=/");
        jar.applySetCookie(java.net.URI.create("https://canvas.ssu.ac.kr/"), "_normandy_session=s; Path=/");
        jar.recordCanvasSession(Instant.parse("2027-01-01T00:00:00Z"));
        LmsProviderSession withCanvas = new LmsProviderSession("student-" + OWNER,
                new LmsCookies(null, OWNER, 1L, jar.serialize()), 1L, Instant.parse("2026-12-05T00:00:00Z"));
        when(sessionStore.session(OWNER)).thenReturn(Optional.of(withCanvas));
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenThrow(new LmsCanvasRejectedException());
        when(canvas.fetchAssignment(any(), eq(DB.id()), eq(31L))).thenThrow(new LmsCanvasRejectedException(true));
        when(canvas.sessionAccepted(any())).thenReturn(false);

        assertThatThrownBy(() -> service.readSyllabus(OWNER, DB.id(), null, null, null))
                .isInstanceOf(LmsSessionExpiredException.class);
        assertThatThrownBy(() -> service.readAssignment(OWNER, DB.id(), 31L, null, null, null))
                .isInstanceOf(LmsSessionExpiredException.class);
    }

    @Test
    void anUnauthenticatedCanvasCookieWithoutAnEstablishedLoginNeverAsksForReLogin() {
        LmsProviderSession anonymous = new LmsProviderSession("student-" + OWNER,
                new LmsCookies("xn_api_token=t; _normandy_session=anonymous", OWNER, 1L), 1L,
                Instant.parse("2026-12-05T00:00:00Z"));
        when(sessionStore.session(OWNER)).thenReturn(Optional.of(anonymous));
        when(canvas.fetchSyllabus(any(), eq(DB.id()))).thenThrow(new LmsCanvasRejectedException());

        assertThatThrownBy(() -> service.readSyllabus(OWNER, DB.id(), null, null, null))
                .satisfies(t -> assertThat(((LmsCourseworkException) t).outcome())
                        .isEqualTo(Outcome.LMS_API_UNAVAILABLE));
    }
}
