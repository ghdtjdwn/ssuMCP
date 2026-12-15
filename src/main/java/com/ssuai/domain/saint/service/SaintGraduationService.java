package com.ssuai.domain.saint.service;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.saint.PortalCookies;
import com.ssuai.domain.auth.saint.SaintSessionStore;
import com.ssuai.domain.saint.connector.SaintChapelConnector;
import com.ssuai.domain.saint.connector.SaintGraduationConnector;
import com.ssuai.domain.saint.dto.GraduationRequirementItem;
import com.ssuai.domain.saint.dto.GraduationStatus;
import com.ssuai.global.exception.UnauthorizedException;

@Service
public class SaintGraduationService {

    private static final Logger log = LoggerFactory.getLogger(SaintGraduationService.class);

    private final SaintGraduationConnector connector;
    private final SaintChapelConnector chapelConnector;
    private final SaintReadCache cache;
    // SSU requires 6 chapel semesters for students entering as freshmen, but the
    // number differs for transfer students and can change by regulation, and
    // rusaint does not populate it in the graduation requirements API response —
    // so it is a config knob (ADR 0049) instead of a compile-time constant.
    private final float chapelRequiredSemesters;

    public SaintGraduationService(
            SaintGraduationConnector connector,
            SaintChapelConnector chapelConnector,
            SaintReadCache cache,
            @Value("${ssuai.saint.chapel.required-semesters:6.0}") float chapelRequiredSemesters) {
        this.connector = connector;
        this.chapelConnector = chapelConnector;
        this.cache = cache;
        this.chapelRequiredSemesters = chapelRequiredSemesters;
    }

    public GraduationStatus fetchGraduationRequirements(String studentId) {
        if (studentId == null || studentId.isBlank()) {
            throw new UnauthorizedException();
        }
        GraduationStatus raw = cache.read("graduation", studentId, null,
                session -> connector.fetchGraduationRequirements(session.studentId(), session.cookies()));
        return mergeChapelHistory(raw, studentId);
    }

    private GraduationStatus mergeChapelHistory(GraduationStatus status, String sessionKey) {
        List<GraduationRequirementItem> requirements = status.requirements();
        int chapelIndex = findChapelIndex(requirements);
        if (chapelIndex == -1) {
            return status;
        }
        GraduationRequirementItem chapel = requirements.get(chapelIndex);
        if (chapel.required() != null || chapel.completed() != null) {
            return status; // rusaint already populated chapel data
        }

        int completedSemesters;
        try {
            // Cached on its own: a failed count is not kept, so the next request tries it again.
            completedSemesters = cache.read("graduation-chapel", sessionKey, status.grade(),
                    session -> countCompletedChapelSemesters(
                            session.studentId(), session.cookies(), status.grade()));
        } catch (Exception exception) {
            log.warn("chapel semester count failed for graduation merge: studentId={}",
                    SaintSessionStore.fingerprint(sessionKey), exception);
            return status; // connector threw — leave 0/0 unchanged
        }
        // completedSemesters is authoritative: 0 means genuinely zero passed, not a fetch failure

        boolean satisfied = completedSemesters >= chapelRequiredSemesters;
        GraduationRequirementItem merged = new GraduationRequirementItem(
                chapel.name(), chapel.category(),
                (float) chapelRequiredSemesters, (float) completedSemesters, 0.0f, satisfied);

        List<GraduationRequirementItem> updated = new ArrayList<>(requirements);
        updated.set(chapelIndex, merged);

        boolean isGraduatable = updated.stream().allMatch(GraduationRequirementItem::satisfied);
        return new GraduationStatus(
                isGraduatable,
                status.studentName(), status.department(), status.grade(),
                status.completedPoints(), status.graduationPoints(),
                updated);
    }

    private int countCompletedChapelSemesters(String studentId, PortalCookies cookies, int grade) {
        int currentYear = java.time.LocalDate.now().getYear();
        int entryYear = (grade > 0) ? currentYear - grade + 1 : currentYear;
        // Let exceptions propagate — caller (mergeChapelHistory) handles them.
        return chapelConnector.countChapelPassedSemesters(studentId, cookies, entryYear);
    }

    private static int findChapelIndex(List<GraduationRequirementItem> requirements) {
        for (int i = 0; i < requirements.size(); i++) {
            if (requirements.get(i).name().contains("채플")) {
                return i;
            }
        }
        return -1;
    }
}
