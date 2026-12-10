package com.ssuai.domain.library.auth;

import java.time.Instant;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface LibrarySessionRepository extends JpaRepository<LibrarySessionEntity, String> {

    @Modifying
    @Query("DELETE FROM LibrarySessionEntity e WHERE e.expiresAt < :now")
    void deleteExpiredBefore(@Param("now") Instant now);

    // Health is written in its own transaction so that it is kept whatever becomes of the
    // caller's, and a failure here cannot roll the caller's work back.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying
    @Query("UPDATE LibrarySessionEntity e SET e.health = 'VALID', e.lastValidatedAt = :now, "
            + "e.lastSuccessfulCallAt = :now, e.failureCode = NULL WHERE e.sessionKey = :sessionKey")
    void markValid(@Param("sessionKey") String sessionKey, @Param("now") Instant now);

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Modifying
    @Query("UPDATE LibrarySessionEntity e SET e.health = 'EXPIRED', e.lastValidatedAt = :now, "
            + "e.lastFailureAt = :now, e.failureCode = :failureCode WHERE e.sessionKey = :sessionKey")
    void markExpired(
            @Param("sessionKey") String sessionKey,
            @Param("now") Instant now,
            @Param("failureCode") String failureCode);
}
