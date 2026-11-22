package com.platform.wikibackend.importapi.upload;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface ImportUploadSessionRepository extends JpaRepository<ImportUploadSession, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from ImportUploadSession s where s.id = :id")
    Optional<ImportUploadSession> findByIdForUpdate(@Param("id") String id);

    Optional<ImportUploadSession> findFirstByImportKeyAndStatusIn(String importKey,
                                                                 Collection<ImportUploadSession.Status> statuses);

    /** 정리 작업 — 상태별로 기준 시각보다 오래된 세션(OPEN은 expiresAt, VERIFYING은 updatedAt). */
    @Query("select s.id from ImportUploadSession s where s.status = :status and s.expiresAt < :before order by s.expiresAt")
    List<String> findExpiredIds(@Param("status") ImportUploadSession.Status status,
                                @Param("before") Instant before, Pageable page);

    @Query("select s.id from ImportUploadSession s where s.status = :status and s.updatedAt < :before order by s.updatedAt")
    List<String> findStaleIds(@Param("status") ImportUploadSession.Status status,
                              @Param("before") Instant before, Pageable page);

    @Query("""
            select count(s) from ImportUploadSession s
             where s.status in :statuses
               and s.pageId in (select p.id from Page p where p.spaceId = :spaceId)
            """)
    long countBySpaceAndStatusIn(@Param("spaceId") long spaceId,
                                 @Param("statuses") Collection<ImportUploadSession.Status> statuses);
}
