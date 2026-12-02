package com.ssuai.domain.lms.cache;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Per-user LMS cache ages (ADR 0105). Each data type gets the shortest age that still saves the
 * repeated walks of one LLM session; zero turns that cache off.
 */
@Component
@ConfigurationProperties(prefix = "ssuai.lms.cache")
public class LmsCacheProperties {

    /** Enrolled terms change a few times a year. */
    private Duration termsTtl = Duration.ofMinutes(30);
    /** Course list of a term: changes only on add/drop. */
    private Duration coursesTtl = Duration.ofMinutes(10);
    /** Weekly modules and materials: a week opening on schedule shows within this. */
    private Duration materialsTtl = Duration.ofMinutes(5);
    /** Assignments and the student's own submission state: short, so a submission shows quickly. */
    private Duration assignmentsTtl = Duration.ofMinutes(2);
    /** Announcements: a new one shows within this. */
    private Duration announcementsTtl = Duration.ofMinutes(5);
    /** Syllabus: edited rarely. */
    private Duration syllabusTtl = Duration.ofMinutes(30);
    /** Entries per cache across all users (LRU). */
    private int capacity = 2_000;
    /**
     * Estimated heap all LMS caches together may hold (ADR 0105 "힙 예산"); split among the caches
     * by {@link #share(int)} in 48ths.
     */
    private long maxBytes = 48L * 1024 * 1024;

    /** {@code parts}/48 of {@link #maxBytes}. */
    public long share(int parts) {
        return maxBytes * parts / 48;
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    public void setMaxBytes(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    public Duration getTermsTtl() {
        return termsTtl;
    }

    public void setTermsTtl(Duration termsTtl) {
        this.termsTtl = termsTtl;
    }

    public Duration getCoursesTtl() {
        return coursesTtl;
    }

    public void setCoursesTtl(Duration coursesTtl) {
        this.coursesTtl = coursesTtl;
    }

    public Duration getMaterialsTtl() {
        return materialsTtl;
    }

    public void setMaterialsTtl(Duration materialsTtl) {
        this.materialsTtl = materialsTtl;
    }

    public Duration getAssignmentsTtl() {
        return assignmentsTtl;
    }

    public void setAssignmentsTtl(Duration assignmentsTtl) {
        this.assignmentsTtl = assignmentsTtl;
    }

    public Duration getAnnouncementsTtl() {
        return announcementsTtl;
    }

    public void setAnnouncementsTtl(Duration announcementsTtl) {
        this.announcementsTtl = announcementsTtl;
    }

    public Duration getSyllabusTtl() {
        return syllabusTtl;
    }

    public void setSyllabusTtl(Duration syllabusTtl) {
        this.syllabusTtl = syllabusTtl;
    }

    public int getCapacity() {
        return capacity;
    }

    public void setCapacity(int capacity) {
        this.capacity = capacity;
    }
}
