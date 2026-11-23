package com.platform.wikibackend.importapi.upload;

import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 파트 쓰기 잠금(V46) — 같은 파트를 두 요청이 겹쳐 쓰지 않게(Codex 69 P1). 저장소 쓰기 동안 DB 커넥션을 붙들지 않으려고
 * 행 잠금 대신 토큰과 기한을 짧은 트랜잭션으로 잡는다. 기한이 지나면(쓰던 노드가 죽음) 다른 요청이 가져간다.
 */
@Entity
@Table(name = "import_upload_part_lock")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportUploadPartLock {

    @EmbeddedId
    private ImportUploadPart.Key id;

    @Column(nullable = false, length = 36)
    private String token;

    @Column(name = "locked_until", nullable = false)
    private Instant lockedUntil;

    public static ImportUploadPartLock of(String sessionId, int partNumber, String token, Instant until) {
        ImportUploadPartLock l = new ImportUploadPartLock();
        l.id = new ImportUploadPart.Key(sessionId, partNumber);
        l.token = token;
        l.lockedUntil = until;
        return l;
    }

    public boolean heldByOtherAt(String token, Instant now) {
        return !this.token.equals(token) && lockedUntil.isAfter(now);
    }

    public void take(String token, Instant until) {
        this.token = token;
        this.lockedUntil = until;
    }
}
