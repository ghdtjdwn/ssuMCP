package com.ssuai.domain.lms.read;

/** A per-request refusal of the LMS course-work tools; carries only a fixed outcome (ADR 0105). */
public class LmsCourseworkException extends RuntimeException {

    public enum Outcome {
        NOT_FOUND(false,
                "내 수강 과목에서 그 항목을 찾지 못했어요.",
                "The course is not in this user's LMS course list for the term, or the item does not exist "
                        + "or is not visible to the student. Use ids from get_my_lms_courses, "
                        + "get_lms_course_assignments or get_lms_announcements; pass term_id for a past term."),
        LMS_API_UNAVAILABLE(false,
                "지금 연결 방식으로는 LMS에서 이 정보를 가져올 수 없어요.",
                "The LMS (Canvas REST) did not accept the server's session for this data while the LearningX "
                        + "API still does. Use get_my_assignments for unsubmitted items and due dates. Do not retry."),
        TOO_LARGE(false,
                "LMS 응답이 너무 커서 가져오지 않았어요.",
                "The LMS response exceeded the size cap or could not be converted to text in time. "
                        + "Narrow the request (one course_id)."),
        BUSY(true,
                "다른 본문을 변환하는 중이에요. 잠시 후 다시 시도해 주세요.",
                "The server is converting other LMS bodies right now. Retry in a few seconds."),
        TEMPORARY_FAILURE(true,
                "서버에서 내용을 처리하지 못했어요. 잠시 후 다시 시도해 주세요.",
                "The server could not store the text temporarily. Retry later.");

        private final boolean retryable;
        private final String userMessage;
        private final String developerMessage;

        Outcome(boolean retryable, String userMessage, String developerMessage) {
            this.retryable = retryable;
            this.userMessage = userMessage;
            this.developerMessage = developerMessage;
        }

        public boolean retryable() {
            return retryable;
        }

        public String userMessage() {
            return userMessage;
        }

        public String developerMessage() {
            return name() + ". " + developerMessage;
        }
    }

    private final Outcome outcome;

    public LmsCourseworkException(Outcome outcome) {
        super(outcome.name(), null, false, false);
        this.outcome = outcome;
    }

    public Outcome outcome() {
        return outcome;
    }
}
