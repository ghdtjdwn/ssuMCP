package com.ssuai.domain.saint.service;

import org.springframework.stereotype.Service;

import com.ssuai.domain.saint.connector.SaintGradesConnector;
import com.ssuai.domain.saint.dto.GradesResponse;
import com.ssuai.global.exception.UnauthorizedException;

/**
 * Façade for the realtime u-SAINT grades fetch (Task 16 PR 16c).
 * Mirrors {@link SaintScheduleService}: look the caller's post-SSO portal
 * cookies up in the SAINT session store, hand them to the active
 * {@link SaintGradesConnector}, and forward {@link SaintSessionExpiredException}
 * to the global handler (→ HTTP 401 {@code SAINT_SESSION_EXPIRED}).
 *
 * <p>Results are kept for a few minutes per session ({@link SaintReadCache}):
 * an uncached call re-runs the multi-term prev iterate against ecc.
 */
@Service
public class SaintGradesService {

    private final SaintGradesConnector connector;
    private final SaintReadCache cache;

    public SaintGradesService(SaintGradesConnector connector, SaintReadCache cache) {
        this.connector = connector;
        this.cache = cache;
    }

    public GradesResponse fetchGrades(String studentId) {
        if (studentId == null || studentId.isBlank()) {
            throw new UnauthorizedException();
        }
        return cache.read("grades", studentId, null,
                session -> connector.fetchGrades(session.studentId(), session.cookies()));
    }
}
