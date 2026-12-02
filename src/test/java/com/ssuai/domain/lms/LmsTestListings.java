package com.ssuai.domain.lms;

import static org.mockito.Mockito.mock;

import java.time.Duration;

import com.ssuai.domain.lms.cache.LmsCacheProperties;
import com.ssuai.domain.lms.cache.LmsListingCaches;
import com.ssuai.domain.lms.connector.LmsAssignmentsConnector;
import com.ssuai.domain.lms.connector.LmsMaterialsConnector;
import com.ssuai.domain.lms.service.LmsListingService;

/** Listing services for unit tests. */
public final class LmsTestListings {

    private LmsTestListings() {
    }

    /** Every cache age zero, so each test's stubs answer every call. */
    public static LmsCacheProperties noCaching() {
        LmsCacheProperties ages = new LmsCacheProperties();
        ages.setTermsTtl(Duration.ZERO);
        ages.setCoursesTtl(Duration.ZERO);
        ages.setMaterialsTtl(Duration.ZERO);
        ages.setAssignmentsTtl(Duration.ZERO);
        ages.setAnnouncementsTtl(Duration.ZERO);
        ages.setSyllabusTtl(Duration.ZERO);
        return ages;
    }

    public static LmsListingService uncached(LmsMaterialsConnector connector) {
        return new LmsListingService(connector, mock(LmsAssignmentsConnector.class), new LmsListingCaches(noCaching(), new com.ssuai.domain.auth.lms.LmsSsoProperties()));
    }
}
