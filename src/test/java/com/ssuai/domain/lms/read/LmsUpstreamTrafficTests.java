package com.ssuai.domain.lms.read;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.lms.LmsTestListings;
import com.ssuai.domain.lms.cache.LmsCacheProperties;
import com.ssuai.domain.lms.cache.LmsListingCaches;
import com.ssuai.domain.lms.connector.LmsAssignmentsConnector;
import com.ssuai.domain.lms.connector.LmsCanvasConnector;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAnnouncement;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasAssignment;
import com.ssuai.domain.lms.connector.LmsCanvasConnector.CanvasSyllabus;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsCourseworkDtos.CourseTextResponse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.domain.lms.dto.LmsTermItem;
import com.ssuai.domain.lms.service.LmsAssignmentsService;
import com.ssuai.domain.lms.service.LmsListingService;
import com.ssuai.domain.lms.service.LmsMaterialsService;

/**
 * Upstream requests for one representative study session (ADR 0105), with the per-user caches off
 * (every age zero, the behaviour before this change) and on (the default ages). Each connector call
 * is one upstream request; size-check requests inside a material listing are not counted.
 */
class LmsUpstreamTrafficTests {

    private static final String OWNER = "credential-a";
    private static final Instant NOW = Instant.parse("2026-12-05T00:00:00Z");

    @TempDir
    Path dir;

    @Test
    void theDefaultCachesRemoveMostRepeatedListingRequests() {
        long before = session(LmsTestListings.noCaching());
        long after = session(new LmsCacheProperties());

        assertThat(before).isEqualTo(42);
        assertThat(after).isEqualTo(17);
    }

    private long session(LmsCacheProperties ages) {
        List<LmsCourse> courses = new ArrayList<>();
        for (long id = 1; id <= 5; id++) {
            courses.add(new LmsCourse(id, "과목" + id, "C" + id, 50L));
        }
        LmsMaterialsConnector learningX = mock(LmsMaterialsConnector.class);
        LmsAssignmentsConnector terms = mock(LmsAssignmentsConnector.class);
        LmsCanvasConnector canvas = mock(LmsCanvasConnector.class);
        when(terms.fetchTerms(anyString(), any())).thenReturn(List.of(
                new LmsTermItem(50L, "2026-2", "2026-09-01T00:00:00Z", "2026-12-20T00:00:00Z", true)));
        when(learningX.fetchCourses(anyString(), any(), anyLong())).thenReturn(courses);
        when(learningX.fetchMaterials(anyString(), any(), any(), any())).thenAnswer(invocation -> {
            LmsCourse course = invocation.getArgument(2);
            return List.of(new LmsMaterial("m" + course.id(), course.id(), course.name(), "w1.pdf", "pdf", 10L,
                    "1주차", "자료", "pdf"));
        });
        when(canvas.fetchAssignments(any(), anyLong())).thenAnswer(invocation -> List.of(new CanvasAssignment(
                invocation.<Long>getArgument(1) * 10, invocation.getArgument(1), "과제", "2026-12-20T00:00:00Z", null,
                null, 10.0, List.of("online_upload"), false, null, true, null, List.of(), null)));
        when(canvas.fetchAssignment(any(), anyLong(), anyLong())).thenAnswer(invocation -> new CanvasAssignment(
                invocation.getArgument(2), invocation.getArgument(1), "과제", "2026-12-20T00:00:00Z", null, null,
                10.0, List.of("online_upload"), false, null, true, "<p>" + "요구사항 ".repeat(3_000) + "</p>",
                List.of(), null));
        when(canvas.fetchAnnouncements(any(), any(), anyString(), eq(10))).thenReturn(List.of(
                new CanvasAnnouncement(21L, 1L, "휴강", "2026-12-01T00:00:00Z", "<p>휴강</p>", List.of(), false)));
        when(canvas.fetchAnnouncement(any(), eq(1L), eq(21L))).thenReturn(
                new CanvasAnnouncement(21L, 1L, "휴강", "2026-12-01T00:00:00Z", "<p>휴강</p>", List.of(), false));
        when(canvas.fetchSyllabus(any(), anyLong())).thenReturn(new CanvasSyllabus(1L, "과목1", "<p>계획</p>"));

        LmsSessionStore store = mock(LmsSessionStore.class);
        LmsProviderSession login = new LmsProviderSession("student", new LmsCookies("c", "a", 1L), 1L, NOW);
        when(store.session(OWNER)).thenReturn(Optional.of(login));
        when(store.withSession(eq(OWNER), any())).thenAnswer(invocation -> invocation
                .<Function<LmsProviderSession, Object>>getArgument(1).apply(login));
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        LmsListingService listing = new LmsListingService(learningX, terms, new LmsListingCaches(ages, new LmsSsoProperties(), clock));
        LmsAssignmentsService assignments = new LmsAssignmentsService(terms, store, listing);
        LmsMaterialsService materials = new LmsMaterialsService(store, assignments, listing);
        LmsMaterialReadProperties read = new LmsMaterialReadProperties();
        read.setCacheDir(dir.resolve(ages.getCoursesTtl().isZero() ? "before" : "after").toString());
        LmsCourseworkService coursework = new LmsCourseworkService(store, assignments, listing, canvas, learningX, read, ages, new LmsSsoProperties(),
                new ObjectMapper(), clock);

        // A student preparing for the week: what is due, read two assignments (one in two pages),
        // check announcements and the syllabus, then look at one course's materials and work again.
        assignments.fetchTerms(OWNER);
        materials.listMaterials(OWNER, null, null);
        coursework.listAssignments(OWNER, null, null, null, null);
        CourseTextResponse first = coursework.readAssignment(OWNER, 1L, 10L, null, null, 12_000);
        coursework.readAssignment(OWNER, 1L, 10L, null, first.nextCursor(), 12_000);
        coursework.readAssignment(OWNER, 2L, 20L, null, null, null);
        coursework.listAnnouncements(OWNER, null, null, null, null);
        coursework.readAnnouncement(OWNER, 1L, 21L, null, null, null);
        coursework.readSyllabus(OWNER, 1L, null, null, null);
        materials.listMaterials(OWNER, List.of(1L), null);
        coursework.listAssignments(OWNER, 1L, null, "all", null);
        coursework.readAssignment(OWNER, 1L, 10L, null, null, null);

        return mockingDetails(learningX).getInvocations().size() + mockingDetails(terms).getInvocations().size()
                + mockingDetails(canvas).getInvocations().size();
    }
}
