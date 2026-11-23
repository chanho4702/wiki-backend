package com.platform.wikibackend.importapi;

import com.platform.wikibackend.attachment.AttachmentLifecycleStatus;
import com.platform.wikibackend.attachment.AttachmentReferences;
import com.platform.wikibackend.attachment.AttachmentService;
import com.platform.wikibackend.attachment.AttachmentStorageRouter;
import com.platform.wikibackend.attachment.StoredObject;
import com.platform.wikibackend.domain.Attachment;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.repository.AttachmentRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

/**
 * 이관 첨부의 등록과 멱등 판정 — raw·세션·multipart(호환) 세 입구가 같은 규칙을 탄다(WIKI-2 E-2.2).
 *
 * 판정 순서: ① import key의 원장(import_origin)이 가리키는 살아 있는 첨부, ② 같은 페이지·같은 파일명의 확정 첨부,
 * ③ 둘 다 없으면 새 첨부. ①②에서 sha256이 같으면 UNCHANGED, 다르면 그 첨부를 새 버전으로 갈아끼운다(id 유지).
 * 등록과 원장 기록은 한 트랜잭션이다 — 둘 사이에 죽어도 "등록됐는데 원장이 없다"가 생기지 않는다.
 */
@Component
public class ImportAttachments {

    private final AttachmentService attachments;
    private final AttachmentRepository attachmentRows;
    private final AttachmentStorageRouter storage;
    private final ImportOriginRepository origins;
    private final TransactionTemplate requiresNew;

    public ImportAttachments(AttachmentService attachments, AttachmentRepository attachmentRows,
                             AttachmentStorageRouter storage, ImportOriginRepository origins,
                             PlatformTransactionManager transactions) {
        this.attachments = attachments;
        this.attachmentRows = attachmentRows;
        this.storage = storage;
        this.origins = origins;
        this.requiresNew = new TransactionTemplate(transactions);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 바이트를 받기 **전에** 이미 같은 내용이 있는지 본다 — 재이관은 대부분 여기서 끝나고, 그러면 원본을 다시
     * 읽지도 위키 저장소에 쓰지도 않는다. sha256을 모르면(호환 multipart의 checksum 생략) 판정하지 않는다.
     */
    public Optional<WikiImportResponses.AttachmentRegistered> findUnchanged(long pageId, String filename,
                                                                            String importKey, String sha256) {
        if (sha256 == null) return Optional.empty();
        try {
            return requiresNew.execute(status -> matchAndRemember(pageId, filename, importKey, sha256));
        } catch (DataIntegrityViolationException race) {
            // 같은 키의 원장을 다른 요청이 방금 넣었다 — 다시 보면 그 원장으로 같은 결론이 난다.
            return requiresNew.execute(status -> matchAndRemember(pageId, filename, importKey, sha256));
        }
    }

    /**
     * 같은 내용이 있으면 UNCHANGED. 이때도 키→첨부 원장을 남긴다(Codex 61 P2) — 파일명으로 찾은 경우 원장이 없으면 대조
     * 키셋에서 빠지고, 원본에서 이름이 바뀐 뒤 재시도하면 같은 첨부를 못 찾아 두 벌이 된다.
     */
    private Optional<WikiImportResponses.AttachmentRegistered> matchAndRemember(long pageId, String filename,
                                                                                String importKey, String sha256) {
        Optional<Attachment> match = current(pageId, filename, importKey)
                .filter(a -> sha256.equals(a.getChecksumSha256()));
        if (match.isPresent() && importKey != null) {
            Attachment a = match.get();
            ImportOrigin origin = origins.findByKindAndImportKey(ImportOrigin.Kind.ATTACHMENT, importKey).orElse(null);
            if (origin == null) {
                origins.saveAndFlush(ImportOrigin.of(ImportOrigin.Kind.ATTACHMENT, importKey, a.getId()));
            } else if (origin.getTargetId() != a.getId().longValue()) {
                origin.retarget(a.getId());
            }
        }
        return match.map(a -> registered(a.getId(), AttachmentService.Registration.UNCHANGED,
                a.getSizeBytes(), a.getChecksumSha256()));
    }

    /**
     * 저장소에 들어간 객체를 첨부로 등록한다. UNCHANGED로 끝나면 그 객체는 아무도 가리키지 않으므로 커밋 뒤 지우고,
     * 트랜잭션이 롤백되면(경합 포함) 역시 지운다.
     */
    public WikiImportResponses.AttachmentRegistered register(long actorId, long pageId, String filename,
                                                             String contentType, long sizeBytes, String sha256,
                                                             StoredObject stored, String importKey) {
        return register(actorId, pageId, filename, contentType, sizeBytes, sha256, stored, importKey, true);
    }

    /**
     * @param ownsObject 롤백 시 객체를 지워도 되는가. raw·multipart는 이 요청이 막 올린 객체라 true, 업로드 세션은 같은 객체를
     *                   다른 검증이 이미 등록했을 수 있어 false(Codex 69 P1 — 진 쪽 롤백이 이긴 쪽 객체를 지우던 위험).
     */
    public WikiImportResponses.AttachmentRegistered register(long actorId, long pageId, String filename,
                                                             String contentType, long sizeBytes, String sha256,
                                                             StoredObject stored, String importKey,
                                                             boolean ownsObject) {
        try {
            return requiresNew.execute(status -> {
                if (ownsObject) storage.deleteAfterRollback(stored);
                ImportOrigin origin = importKey == null ? null
                        : origins.findByKindAndImportKey(ImportOrigin.Kind.ATTACHMENT, importKey).orElse(null);
                AttachmentService.Registration result = attachments.registerImported(actorId, pageId, filename,
                        contentType, sizeBytes, sha256, stored, origin == null ? null : origin.getTargetId());
                if (importKey != null) {
                    if (origin == null) {
                        origins.saveAndFlush(ImportOrigin.of(ImportOrigin.Kind.ATTACHMENT, importKey,
                                result.attachmentId()));
                    } else if (origin.getTargetId() != result.attachmentId()) {
                        origin.retarget(result.attachmentId()); // 옛 첨부가 지워져 새 첨부로 들어왔다
                    }
                }
                return registered(result.attachmentId(), result.outcome(), result.sizeBytes(), result.checksum());
            });
        } catch (DataIntegrityViolationException race) {
            // 같은 키로 다른 요청이 방금 등록했다. 그쪽 결과가 정답이다 — 우리 객체는 롤백 훅이 지웠다.
            return findUnchanged(pageId, filename, importKey, sha256).orElseThrow(() -> race);
        }
    }

    private Optional<Attachment> current(long pageId, String filename, String importKey) {
        if (importKey != null) {
            Optional<Attachment> byKey = origins.findByKindAndImportKey(ImportOrigin.Kind.ATTACHMENT, importKey)
                    .flatMap(o -> attachmentRows.findById(o.getTargetId()))
                    .filter(a -> a.getPageId().equals(pageId)
                            && a.getLifecycleStatus() == AttachmentLifecycleStatus.CONFIRMED);
            if (byKey.isPresent()) return byKey;
        }
        return attachmentRows.findByPageIdAndFilenameAndLifecycleStatus(pageId, filename,
                AttachmentLifecycleStatus.CONFIRMED);
    }

    static WikiImportResponses.AttachmentRegistered registered(long id, String outcome, long sizeBytes,
                                                               String sha256) {
        return new WikiImportResponses.AttachmentRegistered(id, AttachmentReferences.inlineUrl(id),
                AttachmentReferences.downloadUrl(id), outcome, sizeBytes, sha256);
    }
}
