package com.ssuai.domain.lms.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.lms.dto.AssignmentItem;

class LmsDashboardDeadlineMessageTests {

    private static final Instant NOW = Instant.parse("2026-12-02T07:00:00Z");
    private static final AssignmentItem OVERDUE = new AssignmentItem("운영체제", "과제1", "assignment", "2026-09-14T14:59:59Z");
    private static final AssignmentItem UPCOMING = new AssignmentItem("운영체제", "과제2", "assignment", "2026-12-07T14:59:59Z");

    @Test
    void countsMissedDeadlinesSeparatelyFromUpcomingOnes() {
        assertThat(LmsDashboardService.deadlineMessage(List.of(OVERDUE, UPCOMING), NOW))
                .isEqualTo("제출 기한이 다가온 과제·퀴즈가 1개, 기한이 지난 미제출 항목이 1개 있습니다.");
        assertThat(LmsDashboardService.deadlineMessage(List.of(OVERDUE), NOW))
                .isEqualTo("제출 기한이 다가온 과제·퀴즈는 없고, 기한이 지난 미제출 항목이 1개 있습니다.");
    }

    @Test
    void keepsExistingWordingWhenNothingIsOverdue() {
        assertThat(LmsDashboardService.deadlineMessage(List.of(UPCOMING), NOW))
                .isEqualTo("제출 기한이 다가온 과제·퀴즈가 1개 있습니다.");
        assertThat(LmsDashboardService.deadlineMessage(List.of(), NOW))
                .isEqualTo("현재 제출 기한이 다가온 과제·퀴즈가 없습니다.");
    }

    @Test
    void treatsUnparseableDueDateAsUpcoming() {
        AssignmentItem odd = new AssignmentItem("운영체제", "과제3", "assignment", "12월 7일");
        assertThat(LmsDashboardService.deadlineMessage(List.of(odd), NOW))
                .isEqualTo("제출 기한이 다가온 과제·퀴즈가 1개 있습니다.");
    }
}
