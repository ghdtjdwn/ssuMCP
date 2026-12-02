package com.ssuai.domain.lms.cache;

import java.net.URI;
import java.time.Clock;
import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.ssuai.domain.auth.lms.LmsSsoProperties;
import com.ssuai.domain.lms.dto.LmsCourse;
import com.ssuai.domain.lms.dto.LmsMaterial;
import com.ssuai.domain.lms.dto.LmsTermItem;

/** The per-user caches of the LMS listing walk (ADR 0105): terms, courses, and each course's materials. */
@Component
public class LmsListingCaches {

    /** Materials of one course, and whether sizes were enriched (HEAD) when they were listed. */
    public record CourseMaterials(List<LmsMaterial> materials, boolean enriched) {}

    private final LmsUserCache<List<LmsTermItem>> terms;
    private final LmsUserCache<List<LmsCourse>> courses;
    private final LmsUserCache<CourseMaterials> materials;

    @Autowired
    public LmsListingCaches(LmsCacheProperties properties, LmsSsoProperties sso) {
        this(properties, sso, Clock.systemUTC());
    }

    public LmsListingCaches(LmsCacheProperties properties, LmsSsoProperties sso, Clock clock) {
        int capacity = properties.getCapacity();
        URI host = URI.create(sso.getCanvasBaseUrl());
        this.terms = new LmsUserCache<>("lms-terms", properties.getTermsTtl(), capacity, properties.share(1), host,
                clock);
        this.courses = new LmsUserCache<>("lms-courses", properties.getCoursesTtl(), capacity, properties.share(2),
                host, clock);
        this.materials = new LmsUserCache<>("lms-materials", properties.getMaterialsTtl(), capacity,
                properties.share(16), host, clock);
    }

    public LmsUserCache<List<LmsTermItem>> terms() {
        return terms;
    }

    public LmsUserCache<List<LmsCourse>> courses() {
        return courses;
    }

    public LmsUserCache<CourseMaterials> materials() {
        return materials;
    }
}
