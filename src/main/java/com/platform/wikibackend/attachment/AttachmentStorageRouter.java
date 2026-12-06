package com.platform.wikibackend.attachment;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.InputStream;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class AttachmentStorageRouter {

    private final Map<StorageBackend, AttachmentStorage> storages;
    private final StorageBackend writeBackend;

    public AttachmentStorageRouter(List<AttachmentStorage> storages,
                                   @Value("${platform.wiki.storage.write-backend:local}") String writeBackend) {
        EnumMap<StorageBackend, AttachmentStorage> indexed = new EnumMap<>(StorageBackend.class);
        for (AttachmentStorage storage : storages) {
            if (indexed.put(storage.backend(), storage) != null) {
                throw new IllegalStateException("중복 첨부 저장소: " + storage.backend());
            }
        }
        this.storages = Map.copyOf(indexed);
        this.writeBackend = StorageBackend.fromConfig(writeBackend);
        require(this.writeBackend);
    }

    public StoredObject store(InputStream input, long contentLength, String contentType) {
        return require(writeBackend).store(input, contentLength, contentType);
    }

    public Resource open(StorageBackend backend, String bucket, String key, String version) {
        return require(backend).open(bucket, key, version);
    }

    public InputStream openRange(StorageBackend backend, String bucket, String key, String version,
                                 long start, long length) {
        return require(backend).openRange(bucket, key, version, start, length);
    }

    /** 신규 쓰기가 가는 저장소 — 이관 프리플라이트(storage-info)가 읽는다. */
    public StorageBackend writeBackend() {
        return writeBackend;
    }

    /** 멀티파트는 항상 신규 쓰기 저장소에서 연다. 이후 파트·완료·중단은 좌표의 backend를 따른다. */
    public MultipartTarget beginMultipart(String contentType) {
        return require(writeBackend).beginMultipart(contentType);
    }

    public String uploadPart(MultipartTarget target, int partNumber, long offset, InputStream input, long length) {
        return require(target.backend()).uploadPart(target, partNumber, offset, input, length);
    }

    public StoredObject completeMultipart(MultipartTarget target, List<CompletedPart> parts) {
        return require(target.backend()).completeMultipart(target, parts);
    }

    public List<UploadedPart> listParts(MultipartTarget target) {
        return require(target.backend()).listParts(target);
    }

    public void abortMultipart(MultipartTarget target) {
        require(target.backend()).abortMultipart(target);
    }

    /**
     * 커밋 뒤 미완료 멀티파트를 버리고 같은 좌표의 완성 객체(있으면)도 지운다 — 문서 영구 삭제가 열린 이관 업로드 세션을
     * 함께 지울 때 쓴다(Codex 69 P2). 롤백되면 세션 행이 살아 있으니 아무것도 하지 않는다. 실패는 WARN(수명주기 규칙이 치운다).
     */
    public void abortAfterCommit(MultipartTarget target) {
        abortAfterCommit(target, null);
    }

    /** completedVersion: 이미 확정된 객체의 버전(버전 관리 버킷) — 있으면 그 버전을 정확히 지운다(null이면 현재 객체 삭제). */
    public void abortAfterCommit(MultipartTarget target, String completedVersion) {
        Runnable cleanup = () -> {
            try {
                require(target.backend()).abortMultipart(target);
            } catch (RuntimeException e) {
                log.warn("미완료 멀티파트 중단 실패: backend={}, key={}", target.backend(), target.key(), e);
            }
            deleteQuietly(target.backend(), target.bucket(), target.key(), completedVersion);
        };
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            cleanup.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cleanup.run();
            }
        });
    }

    /** 확정 전 실패 정리용 — 지우지 못해도 요청은 막지 않는다(고아 객체 WARN). */
    public void deleteNow(StoredObject object) {
        deleteQuietly(object.backend(), object.bucket(), object.key(), object.version());
    }

    /** 업로드 DB 트랜잭션이 실패하면 먼저 저장한 객체를 치운다. */
    public void deleteAfterRollback(StoredObject object) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) {
                    deleteQuietly(object.backend(), object.bucket(), object.key(), object.version());
                }
            }
        });
    }

    /** DB 삭제가 실제 커밋된 뒤에만 객체를 지워 롤백 시 파일 유실을 막는다. */
    public void deleteAfterCommit(StorageBackend backend, String bucket, String key, String version) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            deleteQuietly(backend, bucket, key, version);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteQuietly(backend, bucket, key, version);
            }
        });
    }

    private AttachmentStorage require(StorageBackend backend) {
        AttachmentStorage storage = storages.get(backend);
        if (storage == null) {
            throw new IllegalStateException("활성화되지 않은 첨부 저장소: " + backend);
        }
        return storage;
    }

    private void deleteQuietly(StorageBackend backend, String bucket, String key, String version) {
        try {
            if (!require(backend).delete(bucket, key, version)) {
                log.warn("첨부 객체 삭제 실패(고아 객체): backend={}, bucket={}, key={}, version={}",
                        backend, bucket, key, version);
            }
        } catch (RuntimeException e) {
            log.warn("첨부 객체 삭제 실패(고아 객체): backend={}, bucket={}, key={}, version={}",
                    backend, bucket, key, version, e);
        }
    }
}
