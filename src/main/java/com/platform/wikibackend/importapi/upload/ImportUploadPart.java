package com.platform.wikibackend.importapi.upload;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

/** 받은 파트 하나(V46). 같은 번호 재전송은 이 행을 덮어쓴다. */
@Entity
@Table(name = "import_upload_part")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportUploadPart {

    @EmbeddedId
    private Key id;

    @Column(name = "size_bytes", nullable = false)
    private Long sizeBytes;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(length = 255)
    private String etag;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public static ImportUploadPart of(String sessionId, int partNumber, long sizeBytes, String sha256,
                                      String etag, Instant now) {
        ImportUploadPart p = new ImportUploadPart();
        p.id = new Key(sessionId, partNumber);
        p.sizeBytes = sizeBytes;
        p.sha256 = sha256;
        p.etag = etag;
        p.createdAt = now;
        return p;
    }

    public void overwrite(long sizeBytes, String sha256, String etag, Instant now) {
        this.sizeBytes = sizeBytes;
        this.sha256 = sha256;
        this.etag = etag;
        this.createdAt = now;
    }

    public int partNumber() {
        return id.getPartNumber();
    }

    @Embeddable
    @Getter
    @EqualsAndHashCode
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    public static class Key implements Serializable {
        @Column(name = "session_id", length = 36)
        private String sessionId;

        @Column(name = "part_number")
        private Integer partNumber;

        public Key(String sessionId, int partNumber) {
            this.sessionId = sessionId;
            this.partNumber = partNumber;
        }
    }
}
