package com.ssuai.domain.lms.read;

/**
 * A per-request {@code read_lms_material} refusal. It carries only a fixed outcome: never file
 * names, content ids, upstream URLs or extracted text, so it is safe to log or surface.
 */
public class LmsMaterialReadException extends RuntimeException {

    public enum Outcome {
        MATERIAL_NOT_AVAILABLE(false,
                "아직 공개되지 않았거나 내려받을 수 없는 자료예요.",
                "The content_id is not in this user's LMS material listing (or the week is not open), "
                        + "or LMS did not return a file for it. Use a content_id from get_my_lms_courses; "
                        + "pass the material's courseId as course_id and term_id for a past term."),
        UNSUPPORTED_FORMAT(false,
                "이 형식의 자료는 본문을 읽을 수 없어요. 강의 영상·음성은 읽지 않으며, 다른 파일은 자료 내보내기로 받을 수 있어요.",
                "Readable formats: pdf, docx, pptx, hwpx, txt, md, csv, html, json, xml, java, py, c, cpp. "
                        + "Lecture video/audio is never fetched. For hwp/doc/ppt/xls/xlsx/zip/images "
                        + "offer prepare_lms_material_export instead."),
        FILE_TOO_LARGE(false,
                "자료가 너무 커서 본문을 읽을 수 없어요. 자료 내보내기로 파일을 받아 주세요.",
                "The file exceeds the read size, page or extracted-text limit. "
                        + "Offer prepare_lms_material_export instead."),
        MATERIAL_UNREADABLE(false,
                "암호가 걸려 있거나 손상된 파일이라 본문을 읽을 수 없어요.",
                "The file is encrypted, corrupt or not in the format its extension claims."),
        EXTRACTION_TIMEOUT(false,
                "자료를 읽는 데 시간이 너무 오래 걸려 중단했어요. 자료 내보내기로 파일을 받아 주세요.",
                "Text extraction exceeded the time limit. Retrying will not help; "
                        + "offer prepare_lms_material_export instead."),
        TEMPORARILY_DISABLED(false,
                "지금은 강의자료 본문 읽기를 쓸 수 없어요. 자료 내보내기로 파일을 받아 주세요.",
                "Reading material text (or PDFs) is switched off by the operator. "
                        + "Offer prepare_lms_material_export instead; do not retry."),
        BUSY(true,
                "지금 다른 자료를 읽는 요청이 많아요. 잠시 후 다시 시도해 주세요.",
                "All material-read slots are busy. Retry after a few seconds."),
        TEMPORARY_FAILURE(true,
                "서버에서 자료를 처리하지 못했어요. 잠시 후 다시 시도해 주세요.",
                "The server could not store the material temporarily. Retry later."),
        UPSTREAM_UNAVAILABLE(true,
                "LMS 서버에서 자료를 가져오지 못했어요. 잠시 후 다시 시도해 주세요.",
                "LMS did not answer, or the download stalled past its time limit. Retry later.");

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

    public LmsMaterialReadException(Outcome outcome) {
        super(outcome.name(), null, false, false);
        this.outcome = outcome;
    }

    public Outcome outcome() {
        return outcome;
    }
}
