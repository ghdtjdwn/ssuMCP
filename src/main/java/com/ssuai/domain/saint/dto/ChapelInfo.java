package com.ssuai.domain.saint.dto;

import java.util.List;

/**
 * One semester of chapel information. {@code available=false} means u-SAINT has no chapel record
 * for the student in that semester (e.g. not enrolled in chapel): every attendance field is then
 * null or empty, which is "no record", never "0 absences".
 */
public record ChapelInfo(
        int year,
        String semester,
        String chapelTime,
        String chapelRoom,
        String seatNumber,
        Integer absenceAllowedCount,
        Integer absenceUsedCount,
        String result,
        List<ChapelAttendanceEntry> attendances,
        List<ChapelAbsenceApplication> absenceApplications,
        boolean available
) {

    public ChapelInfo {
        attendances = attendances == null ? List.of() : List.copyOf(attendances);
        absenceApplications = absenceApplications == null ? List.of() : List.copyOf(absenceApplications);
    }

    /** A semester u-SAINT returned a chapel record for. */
    public ChapelInfo(
            int year,
            String semester,
            String chapelTime,
            String chapelRoom,
            String seatNumber,
            Integer absenceAllowedCount,
            Integer absenceUsedCount,
            String result,
            List<ChapelAttendanceEntry> attendances,
            List<ChapelAbsenceApplication> absenceApplications) {
        this(year, semester, chapelTime, chapelRoom, seatNumber, absenceAllowedCount, absenceUsedCount, result,
                attendances, absenceApplications, true);
    }

    /** u-SAINT has no chapel record for the student in this semester. */
    public static ChapelInfo notAvailable(int year, String semester) {
        return new ChapelInfo(year, semester, null, null, null, null, null, null, List.of(), List.of(), false);
    }
}
