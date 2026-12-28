package com.ssuai.domain.notice.repository;

import java.time.LocalDate;
import java.time.Instant;
import java.util.Optional;

import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import com.ssuai.domain.notice.entity.NoticeIndexEntry;

@Repository
public interface NoticeIndexRepository extends JpaRepository<NoticeIndexEntry, Long> {

    Optional<NoticeIndexEntry> findByLink(String link);

    /**
     * Title keyword search with optional category filter.
     * Results are ordered by posting date descending (most recent first),
     * with null dates sorted last, then by index timestamp as tiebreaker.
     * An empty keyword matches all notices.
     */
    @Query("SELECT n FROM NoticeIndexEntry n WHERE "
            + "(:keyword = '' OR LOWER(n.title) LIKE LOWER(CONCAT('%', :keyword, '%'))) "
            + "AND (:category = '' OR n.category = :category) "
            + "ORDER BY n.postedDate DESC NULLS LAST, n.indexedAt DESC")
    Page<NoticeIndexEntry> search(
            @Param("keyword") String keyword,
            @Param("category") String category,
            Pageable pageable);

    /** Posting date of the oldest notice still marked open that no crawl has refreshed since {@code before}. */
    @Query("SELECT MIN(n.postedDate) FROM NoticeIndexEntry n WHERE n.category = :category "
            + "AND n.status = '진행' AND n.indexedAt < :before")
    Optional<LocalDate> findOldestUnrefreshedOpenDate(
            @Param("category") String category, @Param("before") Instant before);

    @Transactional
    @Modifying
    @Query("UPDATE NoticeIndexEntry n SET n.status = '' WHERE n.category = :category "
            + "AND n.status = '진행' AND n.postedDate IS NOT NULL AND n.indexedAt < :before")
    int clearUnrefreshedOpenStatus(@Param("category") String category, @Param("before") Instant before);
}
