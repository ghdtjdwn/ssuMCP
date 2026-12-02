package com.ssuai.domain.lms.read;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.lms.cache.LmsCacheProperties;
import com.ssuai.domain.lms.cache.LmsUserCache;
import com.ssuai.domain.lms.cache.LmsUserCache.Fetched;
import com.ssuai.domain.lms.connector.LmsCanvasConnector;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAnnouncement;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAssignment;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasFile;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasSubmission;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasSyllabus;
import com.ssuai.domain.lms.connector.LmsCanvasRejectedException;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.connector.LmsResponseTooLargeException;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AnnouncementSummary;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AnnouncementsResponse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AssignmentDetails;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AssignmentSummary;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.AssignmentsResponse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.Attachment;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.CourseTextResponse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.Submission;
import com.ssuai.domain.lms.dto.LmsTermSelection;
import com.ssuai.domain.lms.read.LmsCourseworkException.Outcome;
import com.ssuai.domain.lms.read.LmsTextDiskCache.CachedMaterial;
import com.ssuai.domain.lms.read.LmsTextDiskCache.CachedPage;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.domain.lms.service.LmsListingService;
import com.ssuai.domain.lms.service.LmsTermResolver;
import com.ssuai.global.exception.LmsApiException;
import com.ssuai.global.exception.LmsSessionExpiredException;
import com.ssuai.global.exception.UnauthorizedException;

/**
 * The student's own course work beyond lecture files (ADR 0105): assignments with their own
 * submission, announcements, and the syllabus, read from Canvas REST with the session the server
 * already holds. Every request first checks that the course is in the caller's own LMS course list
 * (cached per login); bodies become text through {@link HtmlText} and are paged exactly like
 * read_lms_material, from the same per-owner disk cache. Nothing is fetched from links in bodies,
 * attachments are listed but never downloaded, and other students' data is never requested.
 */
@Service
public class LmsCourseworkService {

    static final int LIST_PAGE = 30;
    static final int PREVIEW_CHARS = 300;
    static final int MAX_ANNOUNCEMENT_COURSES = 20;
    /** HTML bodies converted at once; each Canvas body is at most 4 MiB (ADR 0105 "힙 예산"). */
    static final int MAX_CONCURRENT_CONVERSIONS = 2;
    static final Duration CONVERSION_WAIT = Duration.ofSeconds(5);
    static final Duration CONVERSION_TIME = Duration.ofSeconds(5);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String ATTACHMENTS_NOTE =
            "첨부 파일은 이름·크기만 제공합니다. 이 서버는 Canvas 첨부 파일을 내려받지 않습니다.";

    private record Owned(LmsTermSelection term, Map<Long, LmsCourse> courses, Instant fetchedAt) {}

    private record DetailKey(String kind, long courseId, long itemId) {}

    private record AnnouncementsKey(List<Long> courseIds, String startDate, int limit) {}

    /** What is kept in memory for a body: its metadata and where its text sits in the disk cache. */
    private record TextItem(
            String kind, long courseId, String courseName, Long itemId, String title,
            AssignmentDetails assignment, String postedAt, List<Attachment> attachments, String textKey) {}

    private final LmsSessionStore sessionStore;
    private final LmsAssignmentsService assignmentsService;
    private final LmsListingService listing;
    private final LmsCanvasConnector canvas;
    private final LmsMaterialsConnector learningX;
    private final LmsTextDiskCache texts;
    private final LmsMaterialReadProperties readProperties;
    private final ObjectMapper objectMapper;
    private final String canvasBaseUrl;
    private final Clock clock;
    private final Semaphore conversions = new Semaphore(MAX_CONCURRENT_CONVERSIONS, true);
    private final LmsUserCache<List<CanvasAssignment>> assignments;
    private final LmsUserCache<List<AnnouncementSummary>> announcements;
    private final LmsUserCache<TextItem> assignmentTexts;
    private final LmsUserCache<TextItem> announcementTexts;
    private final LmsUserCache<TextItem> syllabusTexts;

    @Autowired
    public LmsCourseworkService(
            LmsSessionStore sessionStore,
            LmsAssignmentsService assignmentsService,
            LmsListingService listing,
            LmsCanvasConnector canvas,
            LmsMaterialsConnector learningX,
            LmsMaterialReadProperties readProperties,
            LmsCacheProperties cacheProperties,
            LmsSsoProperties ssoProperties,
            ObjectMapper objectMapper) {
        this(sessionStore, assignmentsService, listing, canvas, learningX, readProperties, cacheProperties,
                ssoProperties, objectMapper, Clock.systemUTC());
    }

    LmsCourseworkService(
            LmsSessionStore sessionStore,
            LmsAssignmentsService assignmentsService,
            LmsListingService listing,
            LmsCanvasConnector canvas,
            LmsMaterialsConnector learningX,
            LmsMaterialReadProperties readProperties,
            LmsCacheProperties cacheProperties,
            LmsSsoProperties ssoProperties,
            ObjectMapper objectMapper,
            Clock clock) {
        this.sessionStore = sessionStore;
        this.assignmentsService = assignmentsService;
        this.listing = listing;
        this.canvas = canvas;
        this.learningX = learningX;
        this.texts = new LmsTextDiskCache(textCacheProperties(readProperties), objectMapper);
        this.readProperties = readProperties;
        this.objectMapper = objectMapper;
        this.canvasBaseUrl = ssoProperties.getCanvasBaseUrl();
        this.clock = clock;
        int capacity = cacheProperties.getCapacity();
        URI host = URI.create(canvasBaseUrl);
        this.assignments = new LmsUserCache<>("lms-assignments", cacheProperties.getAssignmentsTtl(), capacity,
                cacheProperties.share(12), host, clock);
        this.announcements = new LmsUserCache<>("lms-announcements", cacheProperties.getAnnouncementsTtl(), capacity,
                cacheProperties.share(8), host, clock);
        this.assignmentTexts = new LmsUserCache<>("lms-assignment-text", cacheProperties.getAssignmentsTtl(),
                capacity, cacheProperties.share(3), host, clock);
        this.announcementTexts = new LmsUserCache<>("lms-announcement-text", cacheProperties.getAnnouncementsTtl(),
                capacity, cacheProperties.share(3), host, clock);
        this.syllabusTexts = new LmsUserCache<>("lms-syllabus-text", cacheProperties.getSyllabusTtl(), capacity,
                cacheProperties.share(3), host, clock);
    }

    /**
     * Course-work text gets its own disk cache next to read_lms_material's, so bodies that change
     * often never push extracted PDFs out (each text key carries the body's hash).
     */
    private static LmsMaterialReadProperties textCacheProperties(LmsMaterialReadProperties material) {
        LmsMaterialReadProperties own = new LmsMaterialReadProperties();
        own.setCacheDir(material.getCacheDir() + "-coursework");
        own.setCacheTtl(material.getCacheTtl());
        own.setCacheMaxEntries(500);
        own.setCacheMaxBytes(64L * 1024 * 1024);
        return own;
    }

    /** Bounded HTML conversion: at most two at once and a deadline, like the other extractions. */
    private String text(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        boolean acquired;
        try {
            acquired = conversions.tryAcquire(CONVERSION_WAIT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new LmsCourseworkException(Outcome.BUSY);
        }
        if (!acquired) {
            throw new LmsCourseworkException(Outcome.BUSY);
        }
        try {
            return HtmlText.toText(html, canvasBaseUrl, CONVERSION_TIME);
        } catch (HtmlText.DeadlineExceededException tooSlow) {
            throw new LmsCourseworkException(Outcome.TOO_LARGE);
        } finally {
            conversions.release();
        }
    }

    public AssignmentsResponse listAssignments(String owner, Long courseId, Long termId, String scope, String cursor) {
        boolean upcoming = scope == null || scope.isBlank() || "upcoming".equals(scope);
        if (!upcoming && !"all".equals(scope)) {
            throw new IllegalArgumentException("scope는 upcoming 또는 all이어야 해요. 받은 값: " + scope);
        }
        long offset = TextPaging.decodeCursor(cursor, objectMapper);
        Owned owned = owned(owner, termId);
        List<LmsCourse> targets = courseId == null ? List.copyOf(owned.courses().values())
                : List.of(course(owned, courseId));
        LmsProviderSession session = session(owner);
        Instant fetchedAt = owned.fetchedAt();
        Instant now = clock.instant();
        List<AssignmentSummary> matching = new ArrayList<>();
        List<Long> unavailable = new ArrayList<>();
        for (LmsCourse course : targets) {
            Fetched<List<CanvasAssignment>> fetched;
            try {
                fetched = canvas(owner, owned, () -> assignments.get(owner, session,
                        course.id(), () -> canvas.fetchAssignments(session.cookies(), course.id())));
            } catch (LmsCourseworkException notFound) {
                if (courseId != null || notFound.outcome() != Outcome.NOT_FOUND) {
                    throw notFound;
                }
                unavailable.add(course.id()); // e.g. the course hides its assignments page
                continue;
            }
            fetchedAt = fetchedAt.isBefore(fetched.fetchedAt()) ? fetchedAt : fetched.fetchedAt();
            for (CanvasAssignment assignment : fetched.value()) {
                if (!upcoming || isUpcoming(assignment, now)) {
                    matching.add(summary(assignment, course));
                }
            }
        }
        matching.sort(Comparator.comparing(AssignmentSummary::dueAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(AssignmentSummary::courseId).thenComparing(AssignmentSummary::assignmentId));
        if (offset > matching.size()) {
            throw new IllegalArgumentException("cursor가 이 목록의 범위를 벗어났어요. 이전 응답의 nextCursor를 그대로 전달해 주세요.");
        }
        int from = (int) offset;
        int to = Math.min(matching.size(), from + LIST_PAGE);
        return new AssignmentsResponse(owned.term().selectedTermId(), upcoming ? "upcoming" : "all",
                List.copyOf(matching.subList(from, to)), matching.size(), from,
                to < matching.size() ? TextPaging.encodeCursor(to) : null, List.copyOf(unavailable), fetchedAt);
    }

    public CourseTextResponse readAssignment(
            String owner, long courseId, long assignmentId, Long termId, String cursor, Integer maxChars) {
        return readText(owner, courseId, termId, cursor, maxChars, assignmentTexts,
                new DetailKey("assignment", courseId, assignmentId), (session, course) -> {
                    CanvasAssignment assignment = canvas.fetchAssignment(session.cookies(), courseId, assignmentId);
                    String text = text(assignment.descriptionHtml());
                    AssignmentDetails details = new AssignmentDetails(assignment.dueAt(), assignment.unlockAt(),
                            assignment.lockAt(), assignment.pointsPossible(), assignment.submissionTypes(),
                            assignment.lockedForUser(), assignment.lockExplanation(),
                            submission(assignment.submission()));
                    return store(owner, new TextItem("assignment", courseId, course.name(), assignmentId,
                            assignment.title(), details, null, attachments(assignment.attachments()), null), text);
                });
    }

    public AnnouncementsResponse listAnnouncements(
            String owner, List<Long> courseIds, Long termId, Integer sinceDays, Integer limit) {
        int days = bounded(sinceDays, 30, 1, 120, "since_days");
        int count = bounded(limit, 10, 1, 20, "limit");
        Owned owned = owned(owner, termId);
        List<Long> targets = new ArrayList<>();
        if (courseIds == null || courseIds.isEmpty()) {
            owned.courses().keySet().stream().limit(MAX_ANNOUNCEMENT_COURSES).forEach(targets::add);
        } else {
            if (courseIds.size() > MAX_ANNOUNCEMENT_COURSES) {
                throw new IllegalArgumentException("course_ids는 최대 " + MAX_ANNOUNCEMENT_COURSES + "개까지예요.");
            }
            courseIds.stream().distinct().forEach(id -> targets.add(course(owned, id).id()));
        }
        targets.sort(Comparator.naturalOrder());
        if (targets.isEmpty()) {
            return new AnnouncementsResponse(owned.term().selectedTermId(), days, List.of(), owned.fetchedAt());
        }
        String startDate = LocalDate.ofInstant(clock.instant(), KST).minusDays(days).toString();
        LmsProviderSession session = session(owner);
        // Only the summaries are cached (previews, never the bodies), see ADR 0105 "힙 예산".
        Fetched<List<AnnouncementSummary>> fetched = canvas(owner, owned, () -> announcements.get(owner, session,
                new AnnouncementsKey(List.copyOf(targets), startDate, count),
                () -> summaries(canvas.fetchAnnouncements(session.cookies(), targets, startDate, count), owned)));
        List<AnnouncementSummary> own = fetched.value().stream()
                .filter(summary -> owned.courses().containsKey(summary.courseId()))
                .toList();
        return new AnnouncementsResponse(owned.term().selectedTermId(), days, own, fetched.fetchedAt());
    }

    private List<AnnouncementSummary> summaries(List<CanvasAnnouncement> announcements, Owned owned) {
        List<AnnouncementSummary> summaries = new ArrayList<>();
        for (CanvasAnnouncement announcement : announcements) {
            LmsCourse course = owned.courses().get(announcement.courseId());
            if (course == null) {
                continue; // only the caller's own courses, whatever the upstream returns
            }
            String text = text(announcement.messageHtml());
            String preview = TextPaging.fitSerialized(text.length() > PREVIEW_CHARS
                    ? text.substring(0, PREVIEW_CHARS) : text);
            summaries.add(new AnnouncementSummary(announcement.id(), course.id(), course.name(), announcement.title(),
                    announcement.postedAt(), preview, preview.length() < text.length(),
                    announcement.attachments().size()));
        }
        return List.copyOf(summaries);
    }

    public CourseTextResponse readAnnouncement(
            String owner, long courseId, long announcementId, Long termId, String cursor, Integer maxChars) {
        return readText(owner, courseId, termId, cursor, maxChars, announcementTexts,
                new DetailKey("announcement", courseId, announcementId), (session, course) -> {
                    CanvasAnnouncement announcement = canvas.fetchAnnouncement(
                            session.cookies(), courseId, announcementId);
                    return store(owner, new TextItem("announcement", courseId, course.name(), announcementId,
                            announcement.title(), null, announcement.postedAt(),
                            attachments(announcement.attachments()), null),
                            text(announcement.messageHtml()));
                });
    }

    public CourseTextResponse readSyllabus(String owner, long courseId, Long termId, String cursor, Integer maxChars) {
        return readText(owner, courseId, termId, cursor, maxChars, syllabusTexts,
                new DetailKey("syllabus", courseId, 0L), (session, course) -> {
                    CanvasSyllabus syllabus = canvas.fetchSyllabus(session.cookies(), courseId);
                    return store(owner, new TextItem("syllabus", courseId, course.name(), null,
                            course.name() + " 강의계획서", null, null, List.of(), null),
                            text(syllabus.syllabusHtml()));
                });
    }

    @FunctionalInterface
    private interface TextLoader {
        TextItem load(LmsProviderSession session, LmsCourse course) throws IOException;
    }

    private CourseTextResponse readText(
            String owner, long courseId, Long termId, String cursor, Integer maxChars,
            LmsUserCache<TextItem> cache, DetailKey key, TextLoader loader) {
        int limit = TextPaging.maxChars(maxChars, readProperties);
        long offset = TextPaging.decodeCursor(cursor, objectMapper);
        Owned owned = owned(owner, termId);
        LmsCourse course = course(owned, courseId);
        LmsProviderSession session = session(owner);
        Supplier<TextItem> load = () -> {
            try {
                return loader.load(session, course);
            } catch (IOException diskError) {
                throw new LmsCourseworkException(Outcome.TEMPORARY_FAILURE);
            }
        };
        Fetched<TextItem> fetched = canvas(owner, owned, () -> cache.get(owner, session, key, load));
        Optional<CachedPage> page = texts.read(owner, fetched.value().textKey(), offset, limit);
        if (page.isEmpty()) {
            // The text was evicted from disk while its metadata is still fresh: store it again.
            fetched = new Fetched<>(canvas(owner, owned, load), clock.instant());
            page = texts.read(owner, fetched.value().textKey(), offset, limit);
        }
        CachedPage cached = page.orElseThrow(() -> new LmsCourseworkException(Outcome.TEMPORARY_FAILURE));
        CachedMaterial material = cached.material();
        if (offset > material.totalChars() || cached.startsInsideSurrogatePair()) {
            throw new IllegalArgumentException("cursor가 이 내용의 범위를 벗어났어요. 이전 응답의 nextCursor를 그대로 전달해 주세요.");
        }
        String text = TextPaging.fitSerialized(cached.text());
        long end = offset + text.length();
        long remaining = material.totalChars() - end;
        TextItem item = fetched.value();
        return new CourseTextResponse(item.kind(), item.courseId(), item.courseName(), item.itemId(), item.title(),
                item.assignment(), item.postedAt(), item.attachments(),
                item.attachments().isEmpty() ? null : ATTACHMENTS_NOTE,
                text, offset, text.length(), material.totalChars(), remaining, remaining > 0,
                remaining > 0 ? TextPaging.encodeCursor(end) : null, material.textAvailable(), fetched.fetchedAt());
    }

    /** Writes the text to the per-owner disk cache under a key that changes when the text does. */
    private TextItem store(String owner, TextItem item, String text) throws IOException {
        String bounded = text.length() > readProperties.getMaxTextChars()
                ? text.substring(0, (int) readProperties.getMaxTextChars()) : text;
        String textKey = item.kind() + ":" + item.courseId() + ":" + (item.itemId() == null ? 0 : item.itemId())
                + ":" + digest(bounded);
        Path work = texts.newWorkFile();
        try {
            // REPLACE (the default here) turns a lone surrogate into one '?', so offsets stay exact.
            try (Writer writer = new OutputStreamWriter(Files.newOutputStream(work), StandardCharsets.UTF_8)) {
                writer.write(bounded);
            }
            texts.put(owner, new CachedMaterial(textKey, item.courseId(), item.courseName(), null, item.title(), null,
                    item.kind(), null, List.of(), bounded.length(), !bounded.isBlank()), work);
        } finally {
            Files.deleteIfExists(work);
        }
        return new TextItem(item.kind(), item.courseId(), item.courseName(), item.itemId(), item.title(),
                item.assignment(), item.postedAt(), item.attachments(), textKey);
    }

    /**
     * Canvas calls, with the one ambiguity resolved: a rejection is either an expired login (the
     * LearningX API rejects it too, so the normal AUTH_REQUIRED path marks the session) or Canvas
     * not accepting the server's session (LMS_API_UNAVAILABLE, session untouched).
     */
    private <T> T canvas(String owner, Owned owned, Supplier<T> call) {
        try {
            return call.get();
        } catch (LmsCanvasRejectedException rejected) {
            // "Not authorized for this item" only counts as such while Canvas still knows the
            // session; otherwise it is the session-level rejection below.
            if (rejected.itemLevel() && sessionStore.session(owner)
                    .map(session -> canvas.sessionAccepted(session.cookies())).orElse(false)) {
                throw new LmsCourseworkException(Outcome.NOT_FOUND);
            }
            // A Canvas session from the login (ADR 0106) that Canvas no longer accepts has expired:
            // ask for a new login instead of reporting Canvas as unavailable.
            if (sessionStore.session(owner).map(session -> session.cookies()
                    .canvasSessionEstablished(clock.instant())).orElse(false)) {
                throw new LmsSessionExpiredException("Canvas session is no longer accepted");
            }
            long termId = owned.term().selectedTermId();
            sessionStore.withSession(owner,
                    session -> learningX.fetchCourses(session.studentId(), session.cookies(), termId));
            throw new LmsCourseworkException(Outcome.LMS_API_UNAVAILABLE);
        } catch (LmsResponseTooLargeException tooLarge) {
            throw new LmsCourseworkException(Outcome.TOO_LARGE);
        } catch (LmsApiException protocol) {
            if (protocol.getStatusCode() == 404 || protocol.getStatusCode() == 410) {
                throw new LmsCourseworkException(Outcome.NOT_FOUND);
            }
            throw protocol;
        }
    }

    /** The caller's own courses of the selected term, from the cached listing. */
    private Owned owned(String owner, Long termId) {
        if (owner == null || owner.isBlank()) {
            throw new UnauthorizedException();
        }
        LmsTermSelection term = LmsTermResolver.select(assignmentsService.fetchTerms(owner), termId);
        Fetched<List<LmsCourse>> courses = sessionStore.withSession(owner,
                session -> listing.courses(owner, session, term.selectedTermId()));
        Map<Long, LmsCourse> byId = new LinkedHashMap<>();
        courses.value().forEach(course -> byId.put(course.id(), course));
        return new Owned(term, byId, courses.fetchedAt());
    }

    private static LmsCourse course(Owned owned, long courseId) {
        LmsCourse course = owned.courses().get(courseId);
        if (course == null) {
            throw new LmsCourseworkException(Outcome.NOT_FOUND);
        }
        return course;
    }

    private LmsProviderSession session(String owner) {
        return sessionStore.session(owner).orElseThrow(LmsSessionExpiredException::new);
    }

    /** Not yet handed in and still accepted (no lock date or lock date ahead). */
    private static boolean isUpcoming(CanvasAssignment assignment, Instant now) {
        CanvasSubmission submission = assignment.submission();
        boolean handedIn = submission != null && submission.submittedAt() != null;
        Instant lockAt = instant(assignment.lockAt());
        return !handedIn && !assignment.lockedForUser() && (lockAt == null || lockAt.isAfter(now));
    }

    private static Instant instant(String value) {
        try {
            return value == null ? null : Instant.parse(value);
        } catch (java.time.format.DateTimeParseException unparsable) {
            return null;
        }
    }

    private static AssignmentSummary summary(CanvasAssignment assignment, LmsCourse course) {
        return new AssignmentSummary(assignment.id(), course.id(), course.name(), assignment.title(),
                assignment.dueAt(), assignment.unlockAt(), assignment.lockAt(), assignment.pointsPossible(),
                assignment.submissionTypes(), assignment.lockedForUser(), assignment.hasDescription(),
                assignment.attachments().size(), submission(assignment.submission()));
    }

    private static Submission submission(CanvasSubmission submission) {
        return submission == null ? null : new Submission(submission.state(), submission.submittedAt(),
                submission.late(), submission.missing(), submission.attempt(), submission.score(), submission.grade());
    }

    private static List<Attachment> attachments(List<CanvasFile> files) {
        return files.stream()
                .map(file -> new Attachment(file.id(), file.name(), file.sizeBytes(), file.contentType()))
                .toList();
    }

    private static int bounded(Integer value, int fallback, int min, int max, String name) {
        if (value == null) {
            return fallback;
        }
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + "는 " + min + "~" + max + " 사이여야 해요. 받은 값: " + value);
        }
        return value;
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
