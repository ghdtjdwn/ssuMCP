package com.ssuai.global.access;

import java.time.Instant;
import java.util.regex.Pattern;

/**
 * One access event with both faces (ADR 0107). {@code studentId}, {@code name} and {@code major}
 * go only to the private {@code access_events} table; the shipped log line carries {@code userRef}.
 * Every string is already bounded and from a closed or sanitised set when this is built.
 */
public record AccessEvent(
        Instant ts,
        String service,
        String type,
        String channel,
        String studentId,
        String name,
        String major,
        String userRef,
        String session,
        String client,
        String provider,
        String action,
        String outcome,
        String status,
        int durationMs,
        String ipPrefix,
        AccessGeo.Geo geo,
        String via,
        String ua,
        String rid) {

    private static final Pattern STUDENT_ID = Pattern.compile("[0-9A-Za-z]{4,16}");

    /** Plausible student/login id: the column bound, and nothing that could carry other data. */
    public static boolean isStudentId(String value) {
        return value != null && STUDENT_ID.matcher(value).matches();
    }

    /** Same event with the login profile the provider returned (DB only). */
    AccessEvent withProfile(String profileName, String profileMajor) {
        return new AccessEvent(ts, service, type, channel, studentId, profileName, profileMajor, userRef, session,
                client, provider, action, outcome, status, durationMs, ipPrefix, geo, via, ua, rid);
    }
}
