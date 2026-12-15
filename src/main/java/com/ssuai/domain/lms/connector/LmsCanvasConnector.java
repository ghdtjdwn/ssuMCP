package com.ssuai.domain.lms.connector;

import java.util.List;

import com.ssuai.domain.auth.lms.LmsCookies;

/**
 * Canvas REST ({@code /api/v1}) reads for the student's own course work (ADR 0105): assignments
 * with the student's own submission, announcements, syllabus. Only fields a student sees for
 * themselves are mapped; HTML bodies are returned raw for the service to convert. Attachment
 * download URLs (capability links with a verifier) are never mapped.
 */
public interface LmsCanvasConnector {

    /** Largest Canvas response body read into memory. */
    long MAX_RESPONSE_BYTES = 4L * 1024 * 1024;

    record CanvasFile(long id, String name, Long sizeBytes, String contentType) {}

    /** The caller's own submission. Score and grade are what Canvas shows the student (posted only). */
    record CanvasSubmission(
            String state, String submittedAt, boolean late, boolean missing, Integer attempt,
            Double score, String grade) {}

    record CanvasAssignment(
            long id, long courseId, String title, String dueAt, String unlockAt, String lockAt,
            Double pointsPossible, List<String> submissionTypes, boolean lockedForUser,
            String lockExplanation, boolean hasDescription, String descriptionHtml, List<CanvasFile> attachments,
            CanvasSubmission submission) {}

    record CanvasAnnouncement(
            long id, long courseId, String title, String postedAt, String messageHtml,
            List<CanvasFile> attachments, boolean lockedForUser) {}

    record CanvasSyllabus(long courseId, String courseName, String syllabusHtml) {}

    /** Assignments of one course (at most two pages of 50), descriptions omitted. */
    List<CanvasAssignment> fetchAssignments(LmsCookies cookies, long courseId);

    CanvasAssignment fetchAssignment(LmsCookies cookies, long courseId, long assignmentId);

    /** Announcements of the given courses posted on or after {@code startDate} (yyyy-MM-dd). */
    List<CanvasAnnouncement> fetchAnnouncements(LmsCookies cookies, List<Long> courseIds, String startDate, int limit);

    CanvasAnnouncement fetchAnnouncement(LmsCookies cookies, long courseId, long announcementId);

    CanvasSyllabus fetchSyllabus(LmsCookies cookies, long courseId);

    /**
     * Whether Canvas accepts the session at all ({@code /users/self}); asked only after an
     * item-level "not authorized" answer, to tell a hidden item from a dead session. Nothing of the
     * answer is kept.
     */
    boolean sessionAccepted(LmsCookies cookies);

    /** The account's display name ({@code /users/self} {@code name}), or null when Canvas gives none. */
    String selfName(LmsCookies cookies);

    /** {@link #selfName} for the login path: any failure is null, since the login already succeeded. */
    default String selfNameOrNull(LmsCookies cookies) {
        if (cookies == null) {
            return null;
        }
        try {
            return selfName(cookies);
        } catch (RuntimeException exception) {
            return null;
        }
    }
}
