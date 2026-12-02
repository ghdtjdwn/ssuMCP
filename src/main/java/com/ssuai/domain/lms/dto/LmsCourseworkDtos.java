package com.ssuai.domain.lms.dto;

import java.time.Instant;
import java.util.List;

/** Responses of the LMS course-work tools (ADR 0105). Only what a student sees of their own work. */
public final class LmsCourseworkDtos {

    private LmsCourseworkDtos() {
    }

    /** Identity of a file attached to an assignment or announcement; the download link is not exposed. */
    public record Attachment(long fileId, String name, Long sizeBytes, String contentType) {}

    /** The caller's own submission; score/grade only as Canvas shows them to the student. */
    public record Submission(
            String state, String submittedAt, boolean late, boolean missing, Integer attempt,
            Double score, String grade) {}

    public record AssignmentSummary(
            long assignmentId, long courseId, String courseName, String title, String dueAt, String unlockAt,
            String lockAt, Double pointsPossible, List<String> submissionTypes, boolean lockedForUser,
            boolean hasDescription, int attachmentCount, Submission submission) {}

    /**
     * {@code scope}: "upcoming" (not handed in and still accepted) or "all". {@code unavailableCourseIds}:
     * courses whose assignment list the LMS does not offer (for example a hidden assignments page).
     */
    public record AssignmentsResponse(
            long termId, String scope, List<AssignmentSummary> assignments, int total, int offset,
            String nextCursor, List<Long> unavailableCourseIds, Instant fetchedAt) {}

    public record AnnouncementSummary(
            long announcementId, long courseId, String courseName, String title, String postedAt,
            String preview, boolean previewTruncated, int attachmentCount) {}

    public record AnnouncementsResponse(
            long termId, int sinceDays, List<AnnouncementSummary> announcements, Instant fetchedAt) {}

    public record AssignmentDetails(
            String dueAt, String unlockAt, String lockAt, Double pointsPossible, List<String> submissionTypes,
            boolean lockedForUser, String lockExplanation, Submission submission) {}

    /**
     * One page of an assignment description, announcement or syllabus as text. Paging follows
     * read_lms_material: concatenating pages in {@code nextCursor} order reproduces the whole text.
     */
    public record CourseTextResponse(
            String kind, long courseId, String courseName, Long itemId, String title,
            AssignmentDetails assignment, String postedAt, List<Attachment> attachments, String attachmentsNote,
            String text, long offset, int chars, long totalChars, long remainingChars, boolean truncated,
            String nextCursor, boolean textAvailable, Instant fetchedAt) {}
}
