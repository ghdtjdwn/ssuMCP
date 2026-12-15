package com.ssuai.domain.auth.lms;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import com.ssuai.domain.lms.connector.LmsCanvasConnector;
import com.ssuai.global.access.AccessLog;

/** The profile an LMS login can give: Canvas knows the student's name, not the major. */
@Service
public class LmsLoginProfile {

    private final ObjectProvider<LmsCanvasConnector> canvas;

    public LmsLoginProfile(ObjectProvider<LmsCanvasConnector> canvas) {
        this.canvas = canvas;
    }

    /** Null when no Canvas connector is wired or Canvas does not answer; the login stands either way. */
    public AccessLog.Profile of(LmsCookies cookies) {
        LmsCanvasConnector connector = canvas.getIfAvailable();
        String name = connector == null ? null : connector.selfNameOrNull(cookies);
        return name == null ? null : new AccessLog.Profile(name, null);
    }
}
