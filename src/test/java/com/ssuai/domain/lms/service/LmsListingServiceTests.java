package com.ssuai.domain.lms.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.ssuai.domain.auth.lms.LmsCookies;
import com.ssuai.domain.auth.lms.LmsSessionStore.LmsProviderSession;
import com.ssuai.domain.lms.cache.LmsCacheProperties;
import com.ssuai.domain.lms.cache.LmsListingCaches;
import com.ssuai.domain.lms.connector.LmsAssignmentsConnector;
import com.ssuai.domain.lms.connector.LmsMaterialEnrichmentBudget;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.global.exception.ConnectorUnavailableException;

class LmsListingServiceTests {

    private static final Instant LOGIN = Instant.parse("2026-12-02T01:00:00Z");
    private static final LmsCourse DB = new LmsCourse(101L, "데이터베이스", "CSE301", 50L);

    private final LmsMaterialsConnector materials = mock(LmsMaterialsConnector.class);
    private final LmsAssignmentsConnector assignments = mock(LmsAssignmentsConnector.class);
    private final MutableClock clock = new MutableClock();
    private LmsListingService listing;

    @BeforeEach
    void setUp() {
        listing = new LmsListingService(materials, assignments, new LmsListingCaches(new LmsCacheProperties(), new com.ssuai.domain.auth.lms.LmsSsoProperties(), clock));
        when(materials.fetchCourses(anyString(), any(), anyLong())).thenReturn(List.of(DB));
        when(materials.fetchMaterials(anyString(), any(), any(), any())).thenReturn(List.of(
                new LmsMaterial("c1", DB.id(), DB.name(), "a.pdf", "pdf", 10L, "1주차", "a", "pdf")));
    }

    private static LmsProviderSession session(String owner, Instant loginAt) {
        return new LmsProviderSession("student-" + owner, new LmsCookies("c", owner, 1L), 1L, loginAt);
    }

    @Test
    void repeatedListingWithinTheAgeIsServedFromCache() {
        LmsProviderSession owner = session("a", LOGIN);

        listing.courses("a", owner, 50L);
        listing.courses("a", owner, 50L);
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());

        verify(materials, times(1)).fetchCourses(anyString(), any(), anyLong());
        verify(materials, times(1)).fetchMaterials(anyString(), any(), any(), any());
    }

    @Test
    void entriesExpireAfterTheirAge() {
        LmsProviderSession owner = session("a", LOGIN);
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());

        clock.advance(new LmsCacheProperties().getMaterialsTtl().plusSeconds(1));
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());

        verify(materials, times(2)).fetchMaterials(anyString(), any(), any(), any());
    }

    @Test
    void anotherUserOrALaterLoginNeverSeesTheEntry() {
        listing.courses("a", session("a", LOGIN), 50L);

        listing.courses("b", session("b", LOGIN), 50L);
        listing.courses("a", session("a", LOGIN.plusSeconds(60)), 50L);

        verify(materials, times(3)).fetchCourses(anyString(), any(), anyLong());
    }

    @Test
    void upstreamErrorsAreNotCachedAsEmptyResults() {
        when(materials.fetchCourses(anyString(), any(), anyLong()))
                .thenThrow(new ConnectorUnavailableException())
                .thenReturn(List.of(DB));
        LmsProviderSession owner = session("a", LOGIN);

        assertThatThrownBy(() -> listing.courses("a", owner, 50L)).isInstanceOf(ConnectorUnavailableException.class);
        assertThat(listing.courses("a", owner, 50L).value()).containsExactly(DB);
    }

    @Test
    void lookupReusesAListedEntryAndOtherwiseSkipsSizeChecks() {
        LmsProviderSession owner = session("a", LOGIN);

        listing.materialsForLookup("a", owner, DB);
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());
        listing.materialsForLookup("a", owner, DB);

        // one plain fetch for the first lookup, one enriched fetch for the listing, none for the second lookup
        verify(materials, times(2)).fetchMaterials(anyString(), any(), any(), any());
    }

    @Test
    void fetchedAtShowsTheAgeOfACachedListing() {
        LmsProviderSession owner = session("a", LOGIN);
        Instant first = listing.courses("a", owner, 50L).fetchedAt();
        clock.advance(Duration.ofMinutes(3));

        assertThat(listing.courses("a", owner, 50L).fetchedAt()).isEqualTo(first);
    }

    private static String jwt(Instant exp) {
        return "h." + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"exp\":" + exp.getEpochSecond() + "}").getBytes()) + ".s";
    }

    @Test
    void aCachedListingIsNotServedOnceTheLoginsBearerHasExpired() {
        Instant now = clock.instant();
        LmsProviderSession live = new LmsProviderSession("student-a",
                new LmsCookies("xn_api_token=" + jwt(now.plusSeconds(60)), "a", 1L), 1L, LOGIN);
        listing.courses("a", live, 50L);
        listing.courses("a", live, 50L);
        clock.advance(Duration.ofMinutes(2)); // the course listing is still fresh (10 min), the token is not

        assertThatThrownBy(() -> listing.courses("a", live, 50L))
                .isInstanceOf(com.ssuai.global.exception.LmsSessionExpiredException.class);
        assertThatThrownBy(() -> listing.materialsForLookup("a", live, DB))
                .isInstanceOf(com.ssuai.global.exception.LmsSessionExpiredException.class);
        verify(materials, times(1)).fetchCourses(anyString(), any(), anyLong());
    }

    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-02T02:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void aListingWhoseSizeChecksFailedIsNotKeptAsEnriched() {
        LmsProviderSession owner = session("a", LOGIN);
        when(materials.fetchMaterials(anyString(), any(), any(), any())).thenAnswer(invocation -> {
            invocation.<LmsMaterialEnrichmentBudget>getArgument(3).disable();
            return List.of();
        });

        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());
        listing.materials("a", owner, DB, new LmsMaterialEnrichmentBudget());

        verify(materials, times(2)).fetchMaterials(anyString(), any(), any(), any());
    }
}
