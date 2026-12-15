package com.ssuai.domain.saint.service;

import java.util.List;

import org.springframework.stereotype.Service;

import com.ssuai.domain.saint.connector.SaintScholarshipConnector;
import com.ssuai.domain.saint.dto.ScholarshipEntry;
import com.ssuai.global.exception.UnauthorizedException;

@Service
public class SaintScholarshipService {

    private final SaintScholarshipConnector connector;
    private final SaintReadCache cache;

    public SaintScholarshipService(SaintScholarshipConnector connector, SaintReadCache cache) {
        this.connector = connector;
        this.cache = cache;
    }

    public List<ScholarshipEntry> fetchScholarships(String studentId, Integer year) {
        if (studentId == null || studentId.isBlank()) {
            throw new UnauthorizedException();
        }
        if (year != null && year <= 0) {
            throw new IllegalArgumentException("year must be positive");
        }
        List<ScholarshipEntry> entries = cache.read("scholarships", studentId, null,
                session -> connector.fetchScholarships(session.studentId(), session.cookies()));
        if (year == null) {
            return entries;
        }
        return entries.stream()
                .filter(entry -> entry.year() == year)
                .toList();
    }
}
