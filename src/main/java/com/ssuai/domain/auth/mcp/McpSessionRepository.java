package com.ssuai.domain.auth.mcp;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.LockModeType;

public interface McpSessionRepository extends JpaRepository<McpSessionEntity, String> {

    Optional<McpSessionEntity> findBySessionIdAndExpiresAtAfter(String sessionId, Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select e from McpSessionEntity e where e.sessionId = :sessionId and e.expiresAt > :now")
    Optional<McpSessionEntity> findActiveByIdForUpdate(
            @Param("sessionId") String sessionId,
            @Param("now") Instant now);

    /** Transport id fallback lookup (ADR 0036 §1B). */
    Optional<McpSessionEntity> findFirstByTransportSessionIdAndExpiresAtAfterOrderByCreatedAtDesc(
            String transportSessionId,
            Instant now
    );

    /** OAuth sub lookup (ADR 0036 §1C). */
    Optional<McpSessionEntity> findFirstByOauthSubjectAndExpiresAtAfterOrderByCreatedAtDesc(
            String oauthSubject,
            Instant now
    );

    /** Live sessions bound to this OAuth subject, newest first; page past the ones to keep. */
    @Query("select e.sessionId from McpSessionEntity e where e.oauthSubject = :oauthSubject"
            + " and e.expiresAt > :now order by e.createdAt desc")
    List<String> findLiveSessionIdsByOauthSubject(
            @Param("oauthSubject") String oauthSubject,
            @Param("now") Instant now,
            Pageable page);

    int deleteByExpiresAtBefore(Instant now);

    /** One statement, so binds that overlap cannot fail on a row the other one already removed. */
    @Modifying
    @Query("delete from McpSessionEntity e where e.transportSessionId = :transportId and e.expiresAt <= :now")
    int deleteExpiredByTransportId(@Param("transportId") String transportId, @Param("now") Instant now);

    /** Student id confirmed by the login that linked the session (ADR 0107); touches no other column. */
    @Modifying
    @Transactional
    @Query("update McpSessionEntity e set e.studentId = :studentId where e.sessionId = :sessionId")
    int updateStudentId(@Param("sessionId") String sessionId, @Param("studentId") String studentId);

    @Query("select e.studentId from McpSessionEntity e where e.sessionId = :sessionId and e.expiresAt > :now")
    List<String> findStudentIdBySessionId(@Param("sessionId") String sessionId, @Param("now") Instant now);

    @Query("select e.studentId from McpSessionEntity e where e.transportSessionId = :transportId"
            + " and e.expiresAt > :now order by e.createdAt desc")
    List<String> findStudentIdByTransportId(@Param("transportId") String transportId, @Param("now") Instant now);
}
