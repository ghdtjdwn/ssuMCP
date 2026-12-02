package com.ssuai.domain.lms.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.lms.cache.LmsListingCaches;
import com.ssuai.domain.lms.cache.LmsListingCaches.CourseMaterials;
import com.ssuai.domain.lms.cache.LmsUserCache.Fetched;
import com.ssuai.domain.lms.connector.LmsAssignmentsConnector;
import com.ssuai.domain.lms.connector.LmsMaterialEnrichmentBudget;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.domain.lms.dto.LmsTermItem;

/**
 * The LMS term → course → module walk, cached per user (ADR 0105). Every LMS tool lists through
 * here, so one LLM session does the walk once per cache age instead of once per call. Callers run
 * inside {@code LmsSessionStore.withSession}, which supplies the current login.
 */
@Service
public class LmsListingService {

    private final LmsMaterialsConnector materialsConnector;
    private final LmsAssignmentsConnector assignmentsConnector;
    private final LmsListingCaches caches;

    public LmsListingService(
            LmsMaterialsConnector materialsConnector,
            LmsAssignmentsConnector assignmentsConnector,
            LmsListingCaches caches) {
        this.materialsConnector = materialsConnector;
        this.assignmentsConnector = assignmentsConnector;
        this.caches = caches;
    }

    public List<LmsTermItem> terms(String owner, LmsProviderSession session) {
        return caches.terms().value(owner, session, "terms",
                () -> assignmentsConnector.fetchTerms(session.studentId(), session.cookies()));
    }

    public Fetched<List<LmsCourse>> courses(String owner, LmsProviderSession session, long termId) {
        return caches.courses().get(owner, session, termId,
                () -> materialsConnector.fetchCourses(session.studentId(), session.cookies(), termId));
    }

    /** Materials with sizes corrected (HEAD), as the listing and export tools show them. */
    public Fetched<CourseMaterials> materials(
            String owner, LmsProviderSession session, LmsCourse course, LmsMaterialEnrichmentBudget budget) {
        // A listing whose size checks failed or were skipped is served but not kept as "enriched".
        return caches.materials().get(owner, session, new MaterialsPart(course.id(), true),
                () -> new CourseMaterials(materialsConnector.fetchMaterials(
                        session.studentId(), session.cookies(), course, budget), true),
                listed -> budget.isAvailable());
    }

    /** Materials for an ownership lookup: a listed (enriched) entry if fresh, else a plain fetch. */
    public List<LmsMaterial> materialsForLookup(String owner, LmsProviderSession session, LmsCourse course) {
        return caches.materials().peek(owner, session, new MaterialsPart(course.id(), true))
                .map(fetched -> fetched.value().materials())
                .orElseGet(() -> caches.materials().value(owner, session, new MaterialsPart(course.id(), false),
                        () -> {
                            LmsMaterialEnrichmentBudget noEnrichment = new LmsMaterialEnrichmentBudget();
                            noEnrichment.disable();
                            return new CourseMaterials(materialsConnector.fetchMaterials(
                                    session.studentId(), session.cookies(), course, noEnrichment), false);
                        }).materials());
    }

    private record MaterialsPart(long courseId, boolean enriched) {}
}
