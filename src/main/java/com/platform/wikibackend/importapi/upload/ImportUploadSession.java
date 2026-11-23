package com.platform.wikibackend.importapi.upload;

import com.platform.wikibackend.attachment.MultipartTarget;
import com.platform.wikibackend.attachment.StorageBackend;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

/**
 * 이관 대형 첨부 업로드 세션(V46, WIKI-2 W2). 위키가 저장 좌표·완료·등록을 소유한다 — 엔진은 id와 파트 번호만 안다.
 *
 * 상태: OPEN → (VERIFYING) → COMPLETED | FAILED | ABORTED. 종료 상태에서는 파트를 받지 않는다.
 */
@Entity
@Table(name = "import_upload_session")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ImportUploadSession {

    public enum Status { OPEN, VERIFYING, COMPLETED, FAILED, ABORTED }

    @Id
    @Column(length = 36)
    private String id;

    @Column(name = "page_id", nullable = false, updatable = false)
    private Long pageId;

    @Column(name = "import_key", length = 200, updatable = false)
    private String importKey;

    @Column(name = "actor_id", nullable = false, updatable = false)
    private Long actorId;

    @Column(nullable = false, length = 255, updatable = false)
    private String filename;

    @Column(name = "content_type", length = 100)
    private String contentType;

    @Column(name = "size_bytes", nullable = false, updatable = false)
    private Long sizeBytes;

    @Column(nullable = false, length = 64, updatable = false)
    private String sha256;

    @Column(name = "part_size", nullable = false, updatable = false)
    private Long partSize;

    @Column(name = "part_count", nullable = false, updatable = false)
    private Integer partCount;

    @Enumerated(EnumType.STRING)
    @Column(name = "storage_backend", nullable = false, length = 16, updatable = false)
    private StorageBackend storageBackend;

    @Column(name = "storage_bucket", length = 255, updatable = false)
    private String storageBucket;

    @Column(name = "storage_key", nullable = false, length = 64, updatable = false)
    private String storageKey;

    @Column(name = "storage_upload_id", nullable = false, length = 1024, updatable = false)
    private String storageUploadId;

    /** presigned | proxy(UploadModeResolver) — 세션을 열 때 정하고 바꾸지 않는다. */
    @Column(name = "upload_mode", nullable = false, length = 16, updatable = false)
    private String uploadMode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Status status;

    /** complete 요청이 색인 보류(X-Import-Defer-Indexing)였는가 — 비동기 검증 스레드가 같은 값으로 등록한다. */
    @Column(name = "defer_indexing", nullable = false)
    private boolean deferIndexing;

    @Column(name = "verify_owner", length = 36)
    private String verifyOwner;

    @Column(name = "verify_lease_until")
    private Instant verifyLeaseUntil;

    /** multipart 확정이 돌려준 객체 버전(버전 관리 S3 버킷만) — 정리가 이 버전을 정확히 지운다. */
    @Column(name = "completed_version", length = 255)
    private String completedVersion;

    @Column(name = "attachment_id")
    private Long attachmentId;

    @Column(length = 16)
    private String outcome;

    @Column(length = 500)
    private String failure;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    public static ImportUploadSession open(long pageId, String importKey, long actorId, String filename,
                                           long sizeBytes, String sha256, long partSize, int partCount,
                                           MultipartTarget target, String uploadMode, Instant now,
                                           Instant expiresAt) {
        ImportUploadSession s = new ImportUploadSession();
        s.id = UUID.randomUUID().toString();
        s.pageId = pageId;
        s.importKey = importKey;
        s.actorId = actorId;
        s.filename = filename;
        s.sizeBytes = sizeBytes;
        s.sha256 = sha256;
        s.partSize = partSize;
        s.partCount = partCount;
        s.storageBackend = target.backend();
        s.storageBucket = target.bucket();
        s.storageKey = target.key();
        s.storageUploadId = target.uploadId();
        s.uploadMode = uploadMode;
        s.status = Status.OPEN;
        s.createdAt = now;
        s.updatedAt = now;
        s.expiresAt = expiresAt;
        return s;
    }

    public MultipartTarget target() {
        return new MultipartTarget(storageBackend, storageBucket, storageKey, storageUploadId);
    }

    /** 파트 n의 시작 위치와 길이(마지막 파트는 나머지). */
    public long offsetOf(int partNumber) {
        return (partNumber - 1L) * partSize;
    }

    public long lengthOf(int partNumber) {
        return partNumber < partCount ? partSize : sizeBytes - offsetOf(partCount);
    }

    public boolean isPresigned() {
        return "presigned".equals(uploadMode);
    }

    public boolean isOpen() {
        return status == Status.OPEN;
    }

    public void touch(Instant now, Instant expiresAt) {
        this.updatedAt = now;
        this.expiresAt = expiresAt;
    }

    /**
     * 첫 파트에서 판정한 형식. 파트 1이 다시 오면(덮어쓰기) 저장소 내용도 바뀌었으므로 형식도 갈아 끼운다(Codex 69 P2).
     */
    public void detectedContentType(String contentType) {
        this.contentType = contentType;
    }

    /**
     * 검증 임차 획득 — VERIFYING이고 임차가 비었거나 만료됐으면 token이 갖는다. 여러 노드의 정리 작업이 같은 세션을
     * 동시에 확정·등록하지 않게 한다(Codex 69 P1). 호출부가 행 잠금(findByIdForUpdate) 아래에서 부른다.
     */
    public boolean claimVerification(String token, Instant now, Instant until) {
        if (status != Status.VERIFYING) return false;
        if (verifyLeaseUntil != null && verifyLeaseUntil.isAfter(now) && !token.equals(verifyOwner)) return false;
        this.verifyOwner = token;
        this.verifyLeaseUntil = until;
        return true;
    }

    public void completedVersion(String version) {
        this.completedVersion = version;
    }

    public boolean ownsVerification(String token) {
        return token.equals(verifyOwner);
    }

    public void extendVerification(String token, Instant until) {
        if (token.equals(verifyOwner)) this.verifyLeaseUntil = until;
    }

    public void verifying(Instant now, boolean deferIndexing) {
        this.deferIndexing = deferIndexing;
        this.status = Status.VERIFYING;
        this.updatedAt = now;
    }

    public void completed(long attachmentId, String outcome, Instant now) {
        this.status = Status.COMPLETED;
        this.attachmentId = attachmentId;
        this.outcome = outcome;
        this.failure = null;
        this.updatedAt = now;
    }

    public void failed(String failure, Instant now) {
        this.status = Status.FAILED;
        this.failure = failure == null ? null : failure.substring(0, Math.min(failure.length(), 500));
        this.updatedAt = now;
    }

    public void aborted(Instant now) {
        this.status = Status.ABORTED;
        this.updatedAt = now;
    }
}
