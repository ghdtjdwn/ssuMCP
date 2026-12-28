package com.ssuai.domain.lms.service;

import com.ssuai.domain.campus.dto.AcademicCalendarEvent;
import com.ssuai.domain.campus.service.AcademicCalendarService;
import com.ssuai.domain.lms.dto.AssignmentItem;
import com.ssuai.domain.lms.dto.LmsDashboardResponse;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.lms.dto.LmsTermSelection;
import com.ssuai.domain.notice.dto.Notice;
import com.ssuai.domain.notice.service.NoticeService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
public class LmsDashboardService {

    private final LmsAssignmentsService assignmentsService;
    private final AcademicCalendarService academicCalendarService;
    private final NoticeService noticeService;

    public LmsDashboardService(
            LmsAssignmentsService assignmentsService,
            AcademicCalendarService academicCalendarService,
            NoticeService noticeService) {
        this.assignmentsService = assignmentsService;
        this.academicCalendarService = academicCalendarService;
        this.noticeService = noticeService;
    }

    /**
     * Aggregates LMS assignment deadlines, academic calendar events,
     * and active school notices into one dashboard response.
     *
     * @param studentId   authenticated student ID (from LMS session)
     * @param termId      optional term filter; null = current default term
     */
    public LmsDashboardResponse getDashboard(String studentId, Long termId) {
        // 1. Determine current term name
        List<LmsTermItem> terms = assignmentsService.fetchTerms(studentId);
        LmsTermSelection selection = LmsTermResolver.select(terms, termId);
        long resolvedTermId = selection.selectedTermId();
        LmsTermItem currentTerm = terms.stream()
                .filter(t -> t.id() == resolvedTermId)
                .findFirst()
                .orElse(terms.isEmpty() ? null : terms.get(0));
        String termName = currentTerm != null ? currentTerm.name() : "";

        // 2. Upcoming assignment/quiz deadlines
        var assignments = assignmentsService.fetchAssignments(studentId, resolvedTermId);
        List<AssignmentItem> sortedDeadlines = (assignments == null || assignments.items() == null)
                ? List.of()
                : assignments.items().stream()
                        .filter(item -> item.dueDate() != null)
                        .sorted(Comparator.comparing(AssignmentItem::dueDate))
                        .toList();

        // 3. Running and upcoming academic calendar events (next 60 days)
        List<AcademicCalendarEvent> calendarEvents = fetchUpcomingCalendarEvents();

        // 4. Active notices
        var noticeResponse = noticeService.getActiveNotices(null, null);
        List<Notice> notices = noticeResponse != null && noticeResponse.items() != null
                ? noticeResponse.items()
                : List.of();

        // 5. Build message
        String message = deadlineMessage(sortedDeadlines, Instant.now());

        return new LmsDashboardResponse(
                sortedDeadlines, calendarEvents, notices, termName, message,
                selection.selectedTermId(), selection.selectedTermName(),
                selection.selectedTermType(), selection.selectionReason(),
                selection.availableTermTypes());
    }

    // Helper — fetches academic calendar events running now or starting in the next 60 days
    private List<AcademicCalendarEvent> fetchUpcomingCalendarEvents() {
        ZoneId seoulZone = ZoneId.of("Asia/Seoul");
        LocalDate today = LocalDate.now(seoulZone);
        LocalDate sixtyDaysLater = today.plusDays(60);

        List<AcademicCalendarEvent> events = new ArrayList<>();
        try {
            List<AcademicCalendarEvent> currentYearEvents = academicCalendarService.getCalendar(today.getYear());
            if (currentYearEvents != null) {
                events.addAll(currentYearEvents);
            }
        } catch (Exception e) {
            // Ignore connector failure for resilience
        }

        if (sixtyDaysLater.getYear() > today.getYear()) {
            try {
                List<AcademicCalendarEvent> nextYearEvents = academicCalendarService.getCalendar(sixtyDaysLater.getYear());
                if (nextYearEvents != null) {
                    events.addAll(nextYearEvents);
                }
            } catch (Exception e) {
                // Ignore connector failure for resilience
            }
        }

        return events.stream()
                .filter(event -> {
                    if (event.date() == null || event.date().isBlank()) {
                        return false;
                    }
                    try {
                        LocalDate eventDate = LocalDate.parse(event.date());
                        LocalDate endDate = event.endDate() == null ? eventDate : LocalDate.parse(event.endDate());
                        return !endDate.isBefore(today) && !eventDate.isAfter(sixtyDaysLater);
                    } catch (Exception e) {
                        return false;
                    }
                })
                .sorted(Comparator.comparing(AcademicCalendarEvent::date))
                .toList();
    }

    // upcomingDeadlines lists every unsubmitted item that has a due date, including ones already past it,
    // so the summary must not call a missed deadline "upcoming".
    static String deadlineMessage(List<AssignmentItem> deadlines, Instant now) {
        long overdue = deadlines.stream().filter(item -> isPast(item.dueDate(), now)).count();
        long upcoming = deadlines.size() - overdue;
        if (overdue == 0) {
            return upcoming == 0
                    ? "현재 제출 기한이 다가온 과제·퀴즈가 없습니다."
                    : String.format("제출 기한이 다가온 과제·퀴즈가 %d개 있습니다.", upcoming);
        }
        return upcoming == 0
                ? String.format("제출 기한이 다가온 과제·퀴즈는 없고, 기한이 지난 미제출 항목이 %d개 있습니다.", overdue)
                : String.format("제출 기한이 다가온 과제·퀴즈가 %d개, 기한이 지난 미제출 항목이 %d개 있습니다.", upcoming, overdue);
    }

    private static boolean isPast(String dueDate, Instant now) {
        try {
            return Instant.parse(dueDate).isBefore(now);
        } catch (DateTimeParseException exception) {
            return false;
        }
    }
}
