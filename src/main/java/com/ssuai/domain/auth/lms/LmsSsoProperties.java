package com.ssuai.domain.auth.lms;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "ssuai.lms")
public class LmsSsoProperties {

    private String gwCallbackUrl = "https://lms.ssu.ac.kr/xn-sso/gw-cb.php";
    /** Start of a Canvas login (ADR 0106); called with {@code ?from=web_redirect&cvs_lgn=true}. */
    private String gwStartUrl = "https://lms.ssu.ac.kr/xn-sso/gw.php";
    /** Kill switch for the Canvas web-session step of the login (ADR 0106). */
    private boolean canvasSessionEnabled = true;
    /** Time the whole Canvas part of one login may add before the LearningX login goes on without it. */
    private Duration canvasSessionBudget = Duration.ofSeconds(10);
    private String canvasBaseUrl = "https://canvas.ssu.ac.kr";
    private String commonsBaseUrl = "https://commons.ssu.ac.kr";
    private Duration timeout = Duration.ofSeconds(10);

    public String getGwCallbackUrl() { return gwCallbackUrl; }
    public void setGwCallbackUrl(String gwCallbackUrl) { this.gwCallbackUrl = gwCallbackUrl; }

    public String getGwStartUrl() { return gwStartUrl; }
    public void setGwStartUrl(String gwStartUrl) { this.gwStartUrl = gwStartUrl; }

    public boolean isCanvasSessionEnabled() { return canvasSessionEnabled; }
    public void setCanvasSessionEnabled(boolean canvasSessionEnabled) { this.canvasSessionEnabled = canvasSessionEnabled; }

    public Duration getCanvasSessionBudget() { return canvasSessionBudget; }
    public void setCanvasSessionBudget(Duration canvasSessionBudget) { this.canvasSessionBudget = canvasSessionBudget; }

    public String getCanvasBaseUrl() { return canvasBaseUrl; }
    public void setCanvasBaseUrl(String canvasBaseUrl) { this.canvasBaseUrl = canvasBaseUrl; }

    public String getCommonsBaseUrl() { return commonsBaseUrl; }
    public void setCommonsBaseUrl(String commonsBaseUrl) { this.commonsBaseUrl = commonsBaseUrl; }

    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration timeout) { this.timeout = timeout; }
}
