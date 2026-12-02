package com.ssuai.domain.lms.connector;

/**
 * Canvas REST answered 401/403 or a login page to the server's session cookies. This is not an
 * expired LMS login by itself (the LearningX API may still accept the same session), so it never
 * marks the session expired; the service decides (ADR 0105).
 */
public class LmsCanvasRejectedException extends RuntimeException {

    private final boolean itemLevel;

    public LmsCanvasRejectedException() {
        this(false);
    }

    /**
     * @param itemLevel Canvas said the (known) user may not see this item, as for unpublished or
     *                  hidden content; the caller still has to confirm the session itself is accepted
     */
    public LmsCanvasRejectedException(boolean itemLevel) {
        super("Canvas REST rejected the server session", null, false, false);
        this.itemLevel = itemLevel;
    }

    public boolean itemLevel() {
        return itemLevel;
    }
}
