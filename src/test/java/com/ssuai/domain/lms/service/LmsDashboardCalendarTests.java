package com.ssuai.domain.lms.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.ssuai.domain.campus.dto.AcademicCalendarEvent;
import com.ssuai.domain.campus.service.AcademicCalendarService;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.notice.service.NoticeService;

class LmsDashboardCalendarTests {

    @Test
    void keepsAnEventThatIsStillRunning() {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        LmsAssignmentsService assignments = mock(LmsAssignmentsService.class);
        AcademicCalendarService calendar = mock(AcademicCalendarService.class);
        when(assignments.fetchTerms("20239999")).thenReturn(List.of(
                new LmsTermItem(50L, "2026-2", "2026-09-01T00:00:00Z", "2026-12-20T00:00:00Z", true)));
        when(calendar.getCalendar(today.getYear())).thenReturn(List.of(
                event(today.minusDays(2), today.minusDays(1), "끝난 기간"),
                event(today.minusDays(2), null, "지난 하루 일정"),
                event(today.minusDays(1), today.plusDays(1), "진행 중"),
                event(today.plusDays(1), null, "내일"),
                event(today.plusDays(90), today.plusDays(91), "먼 일정")));

        var dashboard = new LmsDashboardService(assignments, calendar, mock(NoticeService.class))
                .getDashboard("20239999", null);

        assertThat(dashboard.upcomingCalendarEvents())
                .extracting(AcademicCalendarEvent::event)
                .containsExactly("진행 중", "내일");
    }

    @Test
    void rangeThatStartedLastYearStaysInJanuary() {
        AcademicCalendarService yearly = mock(AcademicCalendarService.class);
        AcademicCalendarEvent appeals =
                event(LocalDate.of(2026, 12, 28), LocalDate.of(2027, 1, 3), "성적 이의 신청 처리 기간");
        when(yearly.getCalendar(2026)).thenReturn(List.of(appeals));
        when(yearly.getCalendar(2027)).thenReturn(List.of(event(LocalDate.of(2027, 1, 5), null, "새해 일정")));
        var service = new LmsDashboardService(
                mock(LmsAssignmentsService.class), yearly, mock(NoticeService.class));

        assertThat(service.fetchUpcomingCalendarEvents(LocalDate.of(2027, 1, 1)))
                .extracting(AcademicCalendarEvent::event)
                .containsExactly("성적 이의 신청 처리 기간", "새해 일정");
        assertThat(service.fetchUpcomingCalendarEvents(LocalDate.of(2027, 1, 4)))
                .extracting(AcademicCalendarEvent::event)
                .containsExactly("새해 일정");
    }

    private static AcademicCalendarEvent event(LocalDate start, LocalDate end, String name) {
        return new AcademicCalendarEvent(start.toString(), end == null ? null : end.toString(), name, "");
    }
}
