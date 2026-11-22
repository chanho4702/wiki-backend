package com.platform.wikibackend.importapi.upload;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ImportUploadPartRepository extends JpaRepository<ImportUploadPart, ImportUploadPart.Key> {

    @Query("select p from ImportUploadPart p where p.id.sessionId = :sessionId order by p.id.partNumber")
    List<ImportUploadPart> findBySession(@Param("sessionId") String sessionId);

    @Query("select coalesce(sum(p.sizeBytes), 0) from ImportUploadPart p where p.id.sessionId = :sessionId")
    long sumBytes(@Param("sessionId") String sessionId);

    @Modifying
    @Query("delete from ImportUploadPart p where p.id.sessionId = :sessionId")
    int deleteBySession(@Param("sessionId") String sessionId);
}
