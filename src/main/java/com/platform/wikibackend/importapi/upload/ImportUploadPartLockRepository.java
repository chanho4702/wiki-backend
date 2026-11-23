package com.platform.wikibackend.importapi.upload;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ImportUploadPartLockRepository extends JpaRepository<ImportUploadPartLock, ImportUploadPart.Key> {

    @Modifying
    @Query("delete from ImportUploadPartLock l where l.id.sessionId = :sessionId and l.id.partNumber = :partNumber"
            + " and l.token = :token")
    int release(@Param("sessionId") String sessionId, @Param("partNumber") int partNumber,
                @Param("token") String token);

    @Modifying
    @Query("delete from ImportUploadPartLock l where l.id.sessionId = :sessionId")
    int deleteBySession(@Param("sessionId") String sessionId);
}
