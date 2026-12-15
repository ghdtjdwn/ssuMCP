package com.ssuai.domain.lms.connector;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.global.exception.LmsApiException;

/** Deterministic Canvas data for local runs and tests; course ids follow the mock course list (1, 2). */
@Component
@ConditionalOnProperty(name = "ssuai.connector.lms-canvas", havingValue = "mock", matchIfMissing = true)
public class MockLmsCanvasConnector implements LmsCanvasConnector {

    private static final CanvasAssignment REPORT = new CanvasAssignment(
            11L, 1L, "과제 1: 회귀 분석 보고서", "2026-12-10T14:59:00Z", "2026-12-01T00:00:00Z", null,
            10.0, List.of("online_upload"), false, null, true,
            "<p>첨부한 데이터로 <strong>선형 회귀</strong>를 수행하고 결과를 2쪽 이내로 정리하세요.</p>"
                    + "<ul><li>결정계수 해석</li><li>잔차 분석</li></ul>",
            List.of(new CanvasFile(901L, "data.csv", 2048L, "text/csv")),
            new CanvasSubmission("unsubmitted", null, false, false, null, null, null));

    @Override
    public List<CanvasAssignment> fetchAssignments(LmsCookies cookies, long courseId) {
        return courseId == 1L ? List.of(withoutDescription(REPORT)) : List.of();
    }

    @Override
    public CanvasAssignment fetchAssignment(LmsCookies cookies, long courseId, long assignmentId) {
        if (courseId == 1L && assignmentId == REPORT.id()) {
            return REPORT;
        }
        throw new LmsApiException("Canvas resource not found", 404);
    }

    @Override
    public List<CanvasAnnouncement> fetchAnnouncements(
            LmsCookies cookies, List<Long> courseIds, String startDate, int limit) {
        return courseIds.contains(1L) ? List.of(announcement()) : List.of();
    }

    @Override
    public CanvasAnnouncement fetchAnnouncement(LmsCookies cookies, long courseId, long announcementId) {
        if (courseId == 1L && announcementId == 21L) {
            return announcement();
        }
        throw new LmsApiException("Canvas resource not found", 404);
    }

    @Override
    public CanvasSyllabus fetchSyllabus(LmsCookies cookies, long courseId) {
        return new CanvasSyllabus(courseId, courseId == 1L ? "빅데이터 분석" : "기초 통계학",
                "<h2>평가</h2><table><tr><th>항목</th><th>비율</th></tr><tr><td>중간고사</td><td>30%</td></tr></table>");
    }

    @Override
    public boolean sessionAccepted(LmsCookies cookies) {
        return true;
    }

    @Override
    public String selfName(LmsCookies cookies) {
        return null;
    }

    private static CanvasAnnouncement announcement() {
        return new CanvasAnnouncement(21L, 1L, "중간고사 범위 안내", "2026-12-01T01:00:00Z",
                "<p>중간고사 범위는 <a href=\"https://canvas.ssu.ac.kr/courses/1/pages/range\">이 페이지</a>를 보세요.</p>",
                List.of(), false);
    }

    private static CanvasAssignment withoutDescription(CanvasAssignment assignment) {
        return new CanvasAssignment(assignment.id(), assignment.courseId(), assignment.title(), assignment.dueAt(),
                assignment.unlockAt(), assignment.lockAt(), assignment.pointsPossible(), assignment.submissionTypes(),
                assignment.lockedForUser(), assignment.lockExplanation(), assignment.hasDescription(), null,
                assignment.attachments(), assignment.submission());
    }
}
