package com.ssuai.domain.lms.connector;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.global.exception.LmsSessionExpiredException;

/** Canvas REST reads with the canonical session cookie jar (no bearer token). */
@Component
@ConditionalOnProperty(name = "ssuai.connector.lms-canvas", havingValue = "real")
public class RealLmsCanvasConnector implements LmsCanvasConnector {

    private static final int PAGE_SIZE = 50;
    private static final int MAX_PAGES = 2;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final LmsSsoProperties properties;
    private final ObjectMapper objectMapper;
    private final LmsSessionStore sessionStore;
    private final LmsUpstreamLimiter limiter;

    @Autowired
    public RealLmsCanvasConnector(
            LmsSsoProperties properties,
            ObjectMapper objectMapper,
            LmsSessionStore sessionStore,
            LmsUpstreamLimiter limiter) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.sessionStore = sessionStore;
        this.limiter = limiter;
    }

    @Override
    public List<CanvasAssignment> fetchAssignments(LmsCookies cookies, long courseId) {
        String url = api("/courses/" + courseId + "/assignments?include[]=submission&order_by=due_at&per_page=" + PAGE_SIZE);
        List<CanvasAssignment> result = new ArrayList<>();
        for (JsonNode node : pages(cookies, url)) {
            result.add(assignment(node, courseId, false));
        }
        return List.copyOf(result);
    }

    @Override
    public CanvasAssignment fetchAssignment(LmsCookies cookies, long courseId, long assignmentId) {
        String url = api("/courses/" + courseId + "/assignments/" + assignmentId + "?include[]=submission");
        return assignment(http(cookies, url).getCanvasJson(url, MAX_RESPONSE_BYTES).body(), courseId, true);
    }

    @Override
    public List<CanvasAnnouncement> fetchAnnouncements(
            LmsCookies cookies, List<Long> courseIds, String startDate, int limit) {
        StringBuilder url = new StringBuilder(api("/announcements?per_page=" + Math.min(limit, PAGE_SIZE)));
        for (long courseId : courseIds) {
            url.append("&context_codes[]=course_").append(courseId);
        }
        url.append("&start_date=").append(startDate);
        // Without end_date Canvas stops at start_date + 28 days and silently drops the newest announcements.
        url.append("&end_date=").append(LocalDate.now(KST).plusDays(1));
        JsonNode body = http(cookies, url.toString()).getCanvasJson(url.toString(), MAX_RESPONSE_BYTES).body();
        List<CanvasAnnouncement> result = new ArrayList<>();
        if (body.isArray()) {
            for (JsonNode node : body) {
                if (result.size() >= limit) {
                    break;
                }
                result.add(announcement(node, contextCourse(node.path("context_code").asText(""))));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public CanvasAnnouncement fetchAnnouncement(LmsCookies cookies, long courseId, long announcementId) {
        String url = api("/courses/" + courseId + "/discussion_topics/" + announcementId);
        JsonNode node = http(cookies, url).getCanvasJson(url, MAX_RESPONSE_BYTES).body();
        if (!node.path("is_announcement").asBoolean(false)) {
            // Discussion topics share this endpoint; only announcements are exposed by this tool.
            throw new com.ssuai.global.exception.LmsApiException("not an announcement", 404);
        }
        return announcement(node, courseId);
    }

    @Override
    public CanvasSyllabus fetchSyllabus(LmsCookies cookies, long courseId) {
        String url = api("/courses/" + courseId + "?include[]=syllabus_body");
        JsonNode node = http(cookies, url).getCanvasJson(url, MAX_RESPONSE_BYTES).body();
        return new CanvasSyllabus(courseId, node.path("name").asText(""), text(node, "syllabus_body"));
    }

    @Override
    public boolean sessionAccepted(LmsCookies cookies) {
        String url = api("/users/self");
        try {
            http(cookies, url).getCanvasJson(url, MAX_RESPONSE_BYTES);
            return true;
        } catch (LmsCanvasRejectedException rejected) {
            return false;
        }
    }

    @Override
    public String selfName(LmsCookies cookies) {
        String url = api("/users/self");
        String name = http(cookies, url).getCanvasJson(url, MAX_RESPONSE_BYTES).body().path("name").asText("");
        return name.isBlank() ? null : name;
    }

    private List<JsonNode> pages(LmsCookies cookies, String firstUrl) {
        List<JsonNode> items = new ArrayList<>();
        LmsHttpSession http = http(cookies, firstUrl);
        String url = firstUrl;
        for (int page = 0; page < MAX_PAGES && url != null; page++) {
            LmsHttpSession.CanvasPage result = http.getCanvasJson(url, MAX_RESPONSE_BYTES);
            if (result.body().isArray()) {
                result.body().forEach(items::add);
            }
            url = result.nextUrl();
        }
        return items;
    }

    private static CanvasAssignment assignment(JsonNode node, long courseId, boolean withDescription) {
        List<String> types = new ArrayList<>();
        node.path("submission_types").forEach(type -> types.add(type.asText()));
        JsonNode submission = node.path("submission");
        CanvasSubmission own = submission.isObject() ? new CanvasSubmission(
                text(submission, "workflow_state"),
                text(submission, "submitted_at"),
                submission.path("late").asBoolean(false),
                submission.path("missing").asBoolean(false),
                submission.path("attempt").isNumber() ? submission.path("attempt").asInt() : null,
                submission.path("score").isNumber() ? submission.path("score").asDouble() : null,
                text(submission, "grade")) : null;
        return new CanvasAssignment(
                node.path("id").asLong(),
                courseId,
                node.path("name").asText(""),
                text(node, "due_at"),
                text(node, "unlock_at"),
                text(node, "lock_at"),
                node.path("points_possible").isNumber() ? node.path("points_possible").asDouble() : null,
                List.copyOf(types),
                node.path("locked_for_user").asBoolean(false),
                text(node, "lock_explanation"),
                text(node, "description") != null && !text(node, "description").isBlank(),
                withDescription ? text(node, "description") : null,
                files(node.path("attachments")),
                own);
    }

    private static CanvasAnnouncement announcement(JsonNode node, long courseId) {
        return new CanvasAnnouncement(
                node.path("id").asLong(),
                courseId,
                node.path("title").asText(""),
                text(node, "posted_at"),
                text(node, "message"),
                files(node.path("attachments")),
                node.path("locked_for_user").asBoolean(false));
    }

    private static List<CanvasFile> files(JsonNode attachments) {
        List<CanvasFile> files = new ArrayList<>();
        if (attachments.isArray()) {
            for (JsonNode file : attachments) {
                files.add(new CanvasFile(
                        file.path("id").asLong(),
                        file.path("display_name").asText(file.path("filename").asText("")),
                        file.path("size").isNumber() ? file.path("size").asLong() : null,
                        text(file, "content-type")));
            }
        }
        return List.copyOf(files);
    }

    private static long contextCourse(String contextCode) {
        return contextCode.startsWith("course_") ? parseLong(contextCode.substring("course_".length())) : 0L;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isNull() || value.isMissingNode() ? null : value.asText();
    }

    private String api(String path) {
        return properties.getCanvasBaseUrl() + "/api/v1" + path;
    }

    private LmsHttpSession http(LmsCookies cookies, String url) {
        LmsCookies latest = cookies;
        if (sessionStore != null && cookies.sessionKey() != null && !cookies.sessionKey().isBlank()) {
            latest = sessionStore.cookies(cookies.sessionKey()).orElseThrow(LmsSessionExpiredException::new);
        }
        return new LmsHttpSession(objectMapper, sessionStore, latest, properties.getTimeout(), url, limiter);
    }
}
