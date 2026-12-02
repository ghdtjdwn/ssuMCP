package com.ssuai.domain.lms.connector;

/** An LMS response body larger than the caller's cap; read no further. */
public class LmsResponseTooLargeException extends RuntimeException {
    public LmsResponseTooLargeException() {
        super("LMS response exceeded the size cap", null, false, false);
    }
}
