package com.ssuai.domain.lms.dto;

/**
 * One page of a course material's extracted text ({@code read_lms_material}).
 *
 * <p>{@code offset}/{@code chars} locate {@code text} in the whole document text of
 * {@code totalChars} characters; concatenating every page in {@code nextCursor} order reproduces it
 * exactly. {@code pages} is the PDF page or PPTX slide range this slice covers (null for formats
 * without pages); the text also carries inline "[페이지 n/N]" / "[슬라이드 n/N]" markers to cite.
 * {@code textAvailable=false} with {@code reason="NO_TEXT_LAYER"} means a scanned PDF, and with
 * {@code reason="EMPTY"} a non-PDF file without text.
 */
public record LmsMaterialTextResponse(
        String contentId,
        long courseId,
        String courseName,
        String weekTitle,
        String title,
        String fileName,
        String format,
        PageRange pages,
        String text,
        long offset,
        int chars,
        long totalChars,
        long remainingChars,
        boolean truncated,
        String nextCursor,
        boolean textAvailable,
        String reason) {

    /** 1-based inclusive page or slide numbers. */
    public record PageRange(String unit, int from, int to, int total) {}
}
