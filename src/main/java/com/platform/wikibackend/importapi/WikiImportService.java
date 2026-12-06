package com.platform.wikibackend.importapi;

import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.attachment.AttachmentLifecycleStatus;
import com.platform.wikibackend.attachment.AttachmentService;
import com.platform.wikibackend.audit.AuditService;
import com.platform.wikibackend.comment.CommentService;
import com.platform.wikibackend.config.InternalApi;
import com.platform.wikibackend.domain.Attachment;
import com.platform.wikibackend.domain.AuditAction;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.PageComment;
import com.platform.wikibackend.domain.PageType;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.importapi.ImportedPageWriter.ImportedPage;
import com.platform.wikibackend.importapi.ImportedPageWriter.ImportedRevision;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.permission.PageRestrictionService;
import com.platform.wikibackend.permission.dto.RestrictionPrincipal;
import com.platform.wikibackend.repository.AttachmentRepository;
import com.platform.wikibackend.repository.PageCommentRepository;
import com.platform.wikibackend.repository.PageLabelRepository;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * 이관 데이터를 원본 그대로 받아 넣는 내부 쓰기 창구(W29 X1, 설계 §2).
 *
 * 스스로 도메인 규칙을 만들지 않는다 — 이미 이관 엔진이 쓰던 내부 경로
 * ({@link ImportedPageWriter}, {@link AttachmentService#registerStored},
 * {@link CommentService#createImported}, {@link PageRestrictionService#replaceImported})를
 * HTTP로 감싸기만 한다. 엔진이 별도 서비스로 나간 뒤에도 두 입구가 같은 코드를 타야
 * "위키 안에서는 되는데 API로는 다르게 들어간다"가 생기지 않는다.
 *
 * 권한 검사가 없다. 부르는 쪽은 이미 org-service로 대상 스페이스 ADMIN을 확인한 잡 워커이고,
 * 이 경로는 게이트웨이·nginx가 라우팅하지 않는다. 문 자체는 공유 비밀
 * ({@link com.platform.wikibackend.config.InternalApi})이 지킨다.
 */
@Service
@RequiredArgsConstructor
public class WikiImportService {

    static final int MAX_COMMENT_BATCH = 200;
    static final int MAX_REVISION_BATCH = 100;
    static final int MAX_EXISTS_BATCH = 500;
    /** page_revision.change_note / edited_by_name 컬럼 길이 — 넘기면 저장이 실패한다. */
    static final int MAX_CHANGE_NOTE = 500;
    static final int MAX_EDITOR_NAME = 120;

    private final ImportedPageWriter writer;
    private final AttachmentService attachments;
    private final AttachmentRepository attachmentRows;
    private final CommentService comments;
    private final PageCommentRepository commentRows;
    private final PageRestrictionService restrictions;
    private final PageRepository pages;
    private final PageLabelRepository labels;
    private final com.platform.wikibackend.repository.PageRevisionRepository revisions;
    private final SpaceRepository spaces;
    private final AuditService audit;
    private final ImportAttachments importAttachments;
    private final ImportOriginRepository origins;
    private final ImportSettings settings;
    private final ImportMetrics metrics;
    private final com.platform.wikibackend.importapi.upload.UploadModeResolver uploadModes;
    @org.springframework.beans.factory.annotation.Value("${platform.wiki.import.upload.presign-ttl:PT15M}")
    private java.time.Duration presignTtl;
    private final com.platform.wikibackend.attachment.AttachmentStorageRouter storage;
    private final com.platform.wikibackend.attachment.LocalFileStorage localStorage;
    private final org.springframework.transaction.PlatformTransactionManager transactions;
    @org.springframework.beans.factory.annotation.Value("${platform.wiki.storage.s3.endpoint:}")
    private String s3Endpoint;
    @org.springframework.beans.factory.annotation.Value("${platform.wiki.storage.s3.emulator:}")
    private String s3Emulator;

    // ── 페이지 ──

    /**
     * 새 문서. importKey가 오면 멱등이다 — 같은 키의 문서가 이미 있으면 아무것도 쓰지 않고
     * 그 문서를 돌려준다(EXISTING).
     *
     * 방어가 두 겹인 이유는 경합이다. 조회 후 INSERT 사이에 다른 요청이 같은 키를 넣을 수 있고
     * (잡 재시도, 두 워커가 같은 항목을 집는 경우), 그때는 부분 유니크 인덱스(V38)가 거부한다.
     * 그 거부를 오류로 올리면 엔진은 "실패"로 보고 또 재시도한다 — 실제로는 이미 들어가 있는데도.
     * 그래서 위반을 잡아 다시 찾아보고 같은 결론(EXISTING)으로 수렴시킨다.
     */
    public WikiImportResponses.PageWritten createPage(long actorId, WikiImportRequests.CreatePage req) {
        long spaceId = required(req.spaceId(), "spaceId");
        requireSpace(spaceId);
        if (req.parentId() != null) {
            requirePage(req.parentId());
        }
        Instant createdAt = required(req.createdAt(), "createdAt");
        Instant updatedAt = required(req.updatedAt(), "updatedAt");
        boolean mapped = req.authorId() != null;
        long authorId = mapped ? req.authorId() : actorId;
        // 저장 전에 다듬는다 — 조회 키와 저장 키가 다르면 멱등이 성립하지 않는다.
        String importKey = ImportKeys.forWrite(req.importKey(), "importKey");

        int slots = req.historySlots() == null ? 0 : req.historySlots();
        if (slots < 0) {
            throw new IllegalArgumentException("historySlots는 0 이상이어야 합니다");
        }
        if (slots > 0 && req.revisions() != null && !req.revisions().isEmpty()) {
            throw new IllegalArgumentException("historySlots와 revisions는 함께 보낼 수 없습니다");
        }
        if (slots > maxHistorySlots()) {
            // 보관 정책이 다음 주기에 바로 잘라 낸다(S-51) — 옮기고 지워지는 이력은 처음부터 받지 않는다. 현재본 리비전도
            // 보관 개수에 들어가므로 자리는 keep-count - 1까지다(Codex 61 P2: keep-count와 같으면 가장 오래된 판이 잘렸다).
            throw new IllegalArgumentException("historySlots는 " + maxHistorySlots() + " 이하여야 합니다(리비전 보관 개수 "
                    + settings.getRevisionKeepCount() + " - 현재본 1)");
        }

        Optional<WikiImportResponses.PageWritten> already = existingByKey(importKey);
        if (already.isPresent()) {
            return already.get();
        }

        ImportedPage source = new ImportedPage(spaceId, req.parentId(), importKey,
                required(req.title(), "title"), text(req.content()), authorId,
                req.importedAuthorName(), mapped, req.sourceUrl(), createdAt, updatedAt,
                req.labels(), req.sortOrder(), req.type() == null ? PageType.PAGE : req.type(),
                history(req.revisions()));

        ImportedPageWriter.ImportResult result;
        try {
            result = writer.create(source, slots);
        } catch (DataIntegrityViolationException conflict) {
            // 경합. 방금 누가 같은 키로 넣었다는 뜻이므로 그 문서가 정답이다.
            return existingByKey(importKey).orElseThrow(() -> conflict);
        }
        Page page = requirePage(result.pageId());
        // 문서 한 건당 감사 기록 한 줄 — 첨부·댓글·본문 정리까지 남기면 목록이 이관으로 덮인다.
        audit.recordPage(actorId, AuditAction.IMPORTED, page, "import:page.create");
        return new WikiImportResponses.PageWritten(page.getId(), page.getVersion(),
                WikiImportResponses.PageWritten.CREATED, result.issues());
    }

    public WikiImportResponses.PageWritten reimportPage(long actorId, long pageId,
                                                        WikiImportRequests.ReimportPage req) {
        Page existing = requirePage(pageId);
        Instant updatedAt = required(req.updatedAt(), "updatedAt");
        boolean mapped = req.editorId() != null;
        long editorId = mapped ? req.editorId() : actorId;

        ImportedPage source = new ImportedPage(existing.getSpaceId(), existing.getParentId(), null,
                required(req.title(), "title"), text(req.content()), editorId,
                req.editorName(), mapped, req.sourceUrl(), existing.getCreatedAt(), updatedAt,
                req.labels(), null, existing.getType(), List.of());

        ImportedPageWriter.ImportResult result = writer.update(pageId, source, req.changeNote());
        Page page = requirePage(pageId);
        return new WikiImportResponses.PageWritten(page.getId(), page.getVersion(),
                WikiImportResponses.PageWritten.UPDATED, result.issues());
    }

    public WikiImportResponses.ContentWritten rewriteContent(long actorId, long pageId,
                                                             WikiImportRequests.RewriteContent req) {
        requirePage(pageId);
        String content = text(req.content());
        boolean bump = Boolean.TRUE.equals(req.bumpVersion());
        boolean changed = bump
                ? writer.rewriteBodyAsRevision(pageId, content, actorId, req.changeNote(), req.expectedVersion())
                : writer.rewriteBody(pageId, content, req.expectedVersion());
        Page page = requirePage(pageId);
        return new WikiImportResponses.ContentWritten(page.getId(), page.getVersion(), changed);
    }

    public WikiImportResponses.OrderWritten reorder(long pageId, WikiImportRequests.Reorder req) {
        requirePage(pageId);
        boolean changed = writer.resequence(pageId, req.sortOrder());
        Page page = requirePage(pageId);
        return new WikiImportResponses.OrderWritten(page.getId(), page.getSortOrder(), changed);
    }

    // ── 첨부 ──

    /**
     * 원본 첨부 한 건(multipart, 구버전 엔진 호환). 엔진이 원본에서 받아 그대로 올린다 — 위키 저장소 좌표를 엔진이
     * 알 필요가 없어야 두 서비스가 저장소 구현으로 묶이지 않는다.
     *
     * 예전에는 file.getBytes()로 통째로 힙에 올렸다(S-04). 지금은 스트림으로 저장소에 흘린다. 상한은 여전히 multipart
     * 설정(사용자 업로드와 같은 값)이라, 큰 첨부는 raw(PUT …/attachments/raw)·업로드 세션 경로를 쓴다.
     * 같은 내용이 이미 있으면(checksum을 보냈을 때) 저장소에 쓰지도 않고 UNCHANGED로 끝낸다.
     */
    public WikiImportResponses.AttachmentRegistered registerAttachment(
            long actorId, long pageId, MultipartFile file, String filename, String checksum, String importKey) {
        requirePage(pageId);
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("첨부 파일이 비어 있습니다");
        }
        String name = com.platform.wikibackend.importapi.upload.ImportUploadService.filename(
                (filename == null || filename.isBlank())
                        ? (file.getOriginalFilename() == null ? "unnamed" : file.getOriginalFilename())
                        : filename);
        String declared = checksum == null || checksum.isBlank() ? null
                : com.platform.wikibackend.importapi.upload.ImportUploadService.sha256(checksum, "checksum");
        String key = ImportKeys.forWrite(importKey, InternalApi.IMPORT_KEY_HEADER);
        Optional<WikiImportResponses.AttachmentRegistered> unchanged =
                importAttachments.findUnchanged(pageId, name, key, declared);
        if (unchanged.isPresent()) {
            return unchanged.get();
        }
        AttachmentService.StagedObject staged;
        try (java.io.InputStream in = file.getInputStream()) {
            staged = attachments.stageImported(in, file.getSize());
        } catch (IOException e) {
            throw new UncheckedIOException("이관 첨부 스트림 읽기 실패", e);
        }
        if (declared != null && !declared.equals(staged.checksum())) {
            storage.deleteNow(staged.stored());
            // 기존 계약은 400이었다 — multipart 호환 경로는 그대로 둔다(raw·세션은 422).
            throw new IllegalArgumentException("첨부 checksum이 실제 내용과 다릅니다: " + name);
        }
        return importAttachments.register(actorId, pageId, name, staged.contentType(), staged.sizeBytes(),
                staged.checksum(), staged.stored(), key);
    }

    /**
     * 소형 첨부 raw 업로드(WIKI-2 E-2.2) — multipart가 아니라 본문 그대로의 바이트. 위키는 앞 64바이트만 메모리에 올리고
     * 나머지는 지문을 계산하며 저장소로 흘린다. 선언한 sha256·길이와 다르면 객체를 지우고 422(재전송 가능)를 준다.
     */
    public WikiImportResponses.AttachmentRegistered registerRaw(long actorId, long pageId, String rawFilename,
                                                                String sha256, String importKey, long contentLength,
                                                                java.io.InputStream body) {
        requirePage(pageId);
        if (contentLength < 0) {
            throw new IllegalArgumentException("Content-Length가 필요합니다(chunked 전송은 받지 않습니다)");
        }
        if (contentLength > settings.getRawMaxBytes() || contentLength > settings.getMaxAttachmentBytes()) {
            throw new com.platform.wikibackend.common.PayloadTooLargeException("raw 업로드 상한("
                    + settings.getRawMaxBytes() + "바이트)을 넘습니다 — 업로드 세션(POST /uploads)을 쓰세요");
        }
        String name = com.platform.wikibackend.importapi.upload.ImportUploadService.filename(decodeFilename(rawFilename));
        String declared = com.platform.wikibackend.importapi.upload.ImportUploadService.sha256(sha256, "X-Content-Sha256");
        String key = ImportKeys.forWrite(importKey, InternalApi.IMPORT_KEY_HEADER);
        Optional<WikiImportResponses.AttachmentRegistered> unchanged =
                importAttachments.findUnchanged(pageId, name, key, declared);
        if (unchanged.isPresent()) {
            return unchanged.get(); // 본문은 읽지 않는다 — 재이관의 대부분이 여기서 끝난다
        }
        AttachmentService.StagedObject staged = attachments.stageImported(body, contentLength);
        metrics.raw(contentLength);
        if (!declared.equals(staged.checksum())) {
            storage.deleteNow(staged.stored());
            throw new com.platform.wikibackend.common.IntegrityMismatchException(
                    "첨부 sha256이 실제 내용과 다릅니다: " + name);
        }
        return importAttachments.register(actorId, pageId, name, staged.contentType(), staged.sizeBytes(),
                staged.checksum(), staged.stored(), key);
    }

    /**
     * X-Filename 해석 — RFC 5987 확장형(`UTF-8''%EC%9D%B4…`)이면 퍼센트 디코딩, 아니면 그대로. HTTP 헤더는
     * 비ASCII를 안전하게 싣지 못하므로 엔진은 한글 파일명을 확장형으로 보낸다.
     */
    static String decodeFilename(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        int marker = value.indexOf("''");
        if (marker > 0 && value.substring(0, marker).equalsIgnoreCase("UTF-8")) {
            String encoded = value.substring(marker + 2).replace("+", "%2B"); // attr-char의 +는 문자 그대로다
            try {
                return java.net.URLDecoder.decode(encoded, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("X-Filename의 퍼센트 인코딩이 잘못됐습니다");
            }
        }
        return value;
    }

    /** 첨부 키셋(WIKI-2 E-2.7) — 대용량 페이지 검증이 첨부 전량을 한 응답에 받지 않게. */
    @Transactional(readOnly = true)
    public WikiImportResponses.AttachmentPage attachmentPage(long pageId, Long after, Integer limit) {
        requirePage(pageId);
        int size = limit == null ? 200 : limit;
        if (size < 1 || size > 1000) {
            throw new IllegalArgumentException("limit은 1~1000이어야 합니다");
        }
        List<Attachment> rows = attachmentRows.findPageAfter(pageId, AttachmentLifecycleStatus.CONFIRMED,
                after == null ? 0L : after, org.springframework.data.domain.PageRequest.of(0, size + 1));
        boolean more = rows.size() > size;
        List<Attachment> page = more ? rows.subList(0, size) : rows;
        List<WikiImportResponses.AttachmentItem> items = page.stream()
                .map(a -> new WikiImportResponses.AttachmentItem(a.getId(), a.getFilename(), a.getChecksumSha256(),
                        a.getSizeBytes(), a.getContentType()))
                .toList();
        return new WikiImportResponses.AttachmentPage(items, more ? page.get(page.size() - 1).getId() : null);
    }

    /**
     * 이관 프리플라이트(WIKI-2 E-2.1) — 저장소 종류·업로드 모드 판정·한도. 좌표·자격증명은 싣지 않는다.
     * presignOrigin은 presigned URL의 origin(scheme://host:port)만 — 엔진이 SSRF 허용 목록에 넣는다.
     */
    public WikiImportResponses.StorageInfo storageInfo() {
        com.platform.wikibackend.attachment.StorageBackend backend = storage.writeBackend();
        boolean s3 = backend == com.platform.wikibackend.attachment.StorageBackend.S3;
        boolean emulator = s3 && (s3Emulator == null || s3Emulator.isBlank()
                ? s3Endpoint != null && s3Endpoint.toLowerCase(java.util.Locale.ROOT).contains("s3mock")
                : Boolean.parseBoolean(s3Emulator.trim()));
        Long usable = null;
        if (!s3) {
            long free = localStorage.usableBytes();
            usable = free < 0 ? null : free;
        }
        com.platform.wikibackend.importapi.upload.UploadModeResolver.Decision decision = uploadModes.current();
        boolean presigned = decision.available().contains(
                com.platform.wikibackend.importapi.upload.UploadModeResolver.PRESIGNED);
        return new WikiImportResponses.StorageInfo(backend.name(), emulator, true,
                decision.available(), decision.mode(), decision.reason(), decision.checkedAt(),
                presigned && uploadModes.presigner() != null ? uploadModes.presigner().origin() : null,
                presignTtl.toSeconds(),
                settings.getMaxAttachmentBytes(), settings.getRawMaxBytes(), settings.getPartSizeBytes(),
                ImportSettings.MIN_PART_SIZE, ImportSettings.MAX_PART_SIZE, ImportSettings.MAX_PARTS,
                settings.getSessionTtl().toSeconds(), settings.getMaxConcurrent(), settings.getRevisionKeepCount(),
                usable);
    }

    // ── 댓글 ──

    /**
     * 원본 댓글 한 건. importKey가 오면 멱등이다(S-43) — 같은 키로 이미 만든 댓글이 있으면 쓰지 않고 그 id를
     * 돌려준다(EXISTING). 그 댓글을 사람이 지웠으면 되살리지 않는다(DELETED).
     */
    public WikiImportResponses.CommentWritten createComment(long actorId, long pageId,
                                                            WikiImportRequests.CreateComment req) {
        return createComment(actorId, pageId, req, null);
    }

    public WikiImportResponses.CommentWritten createComment(long actorId, long pageId,
                                                            WikiImportRequests.CreateComment req, String importKey) {
        requirePage(pageId);
        if (req.parentCommentId() != null && !commentRows.existsById(req.parentCommentId())) {
            throw new NotFoundException("코멘트 없음: " + req.parentCommentId());
        }
        required(req.body(), "body");
        return writeComment(actorId, pageId, req.parentCommentId(), req.authorId(), req.authorName(), req.body(),
                req.createdAt(), ImportKeys.forWrite(importKey, InternalApi.IMPORT_KEY_HEADER));
    }

    /**
     * 댓글 청크(WIKI-2 E-2.6) — 순서대로 처리하고, 부모는 같은 배치 앞쪽 또는 이전 요청에서 만든 댓글의 키로 찾는다.
     * 항목마다 자기 트랜잭션이라 중간에 끊겨도 앞쪽은 남고, 재전송하면 그 앞쪽은 EXISTING으로 지나간다.
     */
    public WikiImportResponses.CommentBatchWritten createComments(long actorId, long pageId,
                                                                  WikiImportRequests.CommentBatch req) {
        requirePage(pageId);
        List<WikiImportRequests.BatchComment> items = req == null || req.comments() == null ? List.of() : req.comments();
        if (items.size() > MAX_COMMENT_BATCH) {
            throw new IllegalArgumentException("댓글은 한 번에 " + MAX_COMMENT_BATCH + "건까지 보낼 수 있습니다");
        }
        for (WikiImportRequests.BatchComment item : items) {
            if (ImportKeys.forWrite(item.importKey(), "importKey") == null) {
                throw new IllegalArgumentException("댓글 배치의 importKey는 필수입니다");
            }
            required(item.body(), "body");
        }
        List<WikiImportResponses.CommentResult> results = new ArrayList<>();
        for (WikiImportRequests.BatchComment item : items) {
            String key = ImportKeys.normalize(item.importKey()); // 위 검증 루프에서 형식 확인 완료
            Long parentId = item.parentCommentId();
            String parentKey = ImportKeys.normalize(item.parentImportKey()); // 조회 — 형식 검증 안 함
            if (parentKey != null) {
                parentId = origins.findByKindAndImportKey(ImportOrigin.Kind.COMMENT, parentKey)
                        .map(ImportOrigin::getTargetId).filter(commentRows::existsById).orElse(null);
            } else if (parentId != null && !commentRows.existsById(parentId)) {
                parentId = null;
                parentKey = "";
            }
            if (parentKey != null && parentId == null) {
                results.add(new WikiImportResponses.CommentResult(key, null,
                        WikiImportResponses.CommentWritten.PARENT_NOT_FOUND));
                continue;
            }
            WikiImportResponses.CommentWritten written = writeComment(actorId, pageId, parentId, item.authorId(),
                    item.authorName(), item.body(), item.createdAt(), key);
            results.add(new WikiImportResponses.CommentResult(key, written.commentId(), written.outcome()));
        }
        return new WikiImportResponses.CommentBatchWritten(pageId, results);
    }

    private WikiImportResponses.CommentWritten writeComment(long actorId, long pageId, Long parentId, Long authorId,
                                                            String authorName, String body, java.time.Instant createdAt,
                                                            String importKey) {
        if (importKey != null) {
            Optional<WikiImportResponses.CommentWritten> already = existingComment(importKey);
            if (already.isPresent()) {
                return already.get();
            }
        }
        boolean mapped = authorId != null;
        try {
            return requiresNew().execute(status -> {
                // 대조된 작성자는 우리 사용자로 보여야 한다 — 이름 스냅샷은 못 찾았을 때만 남긴다.
                long commentId = comments.createImported(pageId, parentId, mapped ? authorId : actorId,
                        mapped ? null : authorName, body, createdAt);
                if (importKey != null) {
                    origins.saveAndFlush(ImportOrigin.of(ImportOrigin.Kind.COMMENT, importKey, commentId));
                }
                return new WikiImportResponses.CommentWritten(commentId, WikiImportResponses.CommentWritten.CREATED);
            });
        } catch (DataIntegrityViolationException race) {
            // 같은 키로 방금 다른 요청이 넣었다 — 우리 댓글은 같은 트랜잭션이라 함께 롤백됐다.
            if (importKey == null) throw race;
            return existingComment(importKey).orElseThrow(() -> race);
        }
    }

    private Optional<WikiImportResponses.CommentWritten> existingComment(String importKey) {
        return origins.findByKindAndImportKey(ImportOrigin.Kind.COMMENT, importKey)
                .map(o -> new WikiImportResponses.CommentWritten(o.getTargetId(),
                        commentRows.existsById(o.getTargetId())
                                ? WikiImportResponses.CommentWritten.EXISTING
                                : WikiImportResponses.CommentWritten.DELETED));
    }

    // ── 이력 청크 ──

    /**
     * 예약해 둔 이력 자리(createPage의 historySlots)를 채운다(WIKI-2 E-2.5, S-06). 같은 자리가 이미 차 있으면
     * 쓰지 않는다(EXISTING) — 청크 재전송이 멱등이다. 항목마다 자기 트랜잭션이다.
     */
    public WikiImportResponses.RevisionBatchWritten writeRevisions(long pageId, WikiImportRequests.RevisionBatch req) {
        Page page = requirePage(pageId);
        List<WikiImportRequests.HistoryRevision> items =
                req == null || req.revisions() == null ? List.of() : req.revisions();
        if (items.size() > MAX_REVISION_BATCH) {
            throw new IllegalArgumentException("이력은 한 번에 " + MAX_REVISION_BATCH + "건까지 보낼 수 있습니다");
        }
        for (WikiImportRequests.HistoryRevision item : items) {
            Integer position = item.position();
            if (item.changeNote() != null && item.changeNote().length() > MAX_CHANGE_NOTE) {
                throw new IllegalArgumentException("changeNote는 " + MAX_CHANGE_NOTE + "자 이하여야 합니다: position=" + position);
            }
            if (item.editorName() != null && item.editorName().length() > MAX_EDITOR_NAME) {
                throw new IllegalArgumentException("editorName은 " + MAX_EDITOR_NAME + "자 이하여야 합니다: position=" + position);
            }
            if (position == null || position < 1 || position > page.getImportHistorySlots()) {
                throw new IllegalArgumentException("position은 1~" + page.getImportHistorySlots()
                        + "이어야 합니다: " + position);
            }
        }
        List<WikiImportResponses.RevisionResult> results = new ArrayList<>();
        for (WikiImportRequests.HistoryRevision item : items) {
            boolean created;
            try {
                created = writer.writeHistorySlot(pageId, item.position(),
                        new ImportedRevision(item.title(), text(item.content()), item.editorId(), item.editorName(),
                                item.changeNote(), item.savedAt()));
            } catch (DataIntegrityViolationException race) {
                // 같은 자리를 다른 요청이 방금 채운 경우만 EXISTING이다. 자리가 비어 있으면 경합이 아니라 데이터 오류이므로
                // 그대로 올린다 — 성공으로 보고하면 이력이 조용히 빠진다(Codex 61 P2).
                if (revisions.findByPageIdAndVersion(pageId, item.position()).isEmpty()) throw race;
                created = false;
            }
            results.add(new WikiImportResponses.RevisionResult(item.position(), created
                    ? WikiImportResponses.RevisionResult.CREATED
                    : WikiImportResponses.RevisionResult.EXISTING));
        }
        return new WikiImportResponses.RevisionBatchWritten(pageId, results);
    }

    /** 이력 자리 상한 — 현재본 리비전 1개를 뺀 보관 개수. storage-info의 revisionKeepCount에서 엔진도 같은 값을 계산한다. */
    int maxHistorySlots() {
        return Math.max(0, settings.getRevisionKeepCount() - 1);
    }

    // ── 배치 존재 확인 ──

    /** 존재 확인을 한 번에(S-47) — 페이지당 GET 여러 번이 300만 페이지에서 1,500만 요청이 되던 것을 줄인다. */
    @Transactional(readOnly = true)
    public WikiImportResponses.PagesExist pagesExist(WikiImportRequests.PagesExist req) {
        List<Long> ids = req == null || req.ids() == null ? List.of() : req.ids();
        List<String> keys = req == null || req.importKeys() == null ? List.of()
                : req.importKeys().stream().map(ImportKeys::normalize)
                        .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.size() > MAX_EXISTS_BATCH || keys.size() > MAX_EXISTS_BATCH) {
            throw new IllegalArgumentException("한 번에 " + MAX_EXISTS_BATCH + "개까지 확인할 수 있습니다");
        }
        List<Long> existing = ids.isEmpty() ? List.of()
                : pages.findExistingIds(ids.stream().filter(java.util.Objects::nonNull).distinct().toList())
                        .stream().sorted().toList();
        java.util.Map<String, Long> byKey = new java.util.TreeMap<>();
        if (!keys.isEmpty()) {
            pages.findIdsByImportKeyIn(keys).forEach(row -> byKey.put(row.getImportKey(), row.getId()));
        }
        return new WikiImportResponses.PagesExist(existing, byKey);
    }

    private org.springframework.transaction.support.TransactionTemplate requiresNew() {
        org.springframework.transaction.support.TransactionTemplate template =
                new org.springframework.transaction.support.TransactionTemplate(transactions);
        template.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    @Transactional(readOnly = true)
    public WikiImportResponses.CommentView comment(long commentId) {
        PageComment comment = commentRows.findById(commentId)
                .orElseThrow(() -> new NotFoundException("코멘트 없음: " + commentId));
        return new WikiImportResponses.CommentView(comment.getId(), comment.getPageId(),
                comment.getParentId(), comment.getCreatedAt());
    }

    // ── 제한 ──

    public void replaceRestrictions(long actorId, long pageId,
                                    WikiImportRequests.ReplaceRestrictions req) {
        requirePage(pageId);
        restrictions.replaceImported(pageId, principals(req.view()), principals(req.edit()), actorId);
    }

    // ── 검증 조회 ──

    @Transactional(readOnly = true)
    public WikiImportResponses.PageView page(long pageId) {
        return page(pageId, true);
    }

    /**
     * includeAttachments=false면 첨부 목록을 싣지 않는다(WIKI-2) — 첨부 1만 개 페이지는 응답이 수 MB가 된다(S-47).
     * 기본값은 호환을 위해 true다(엔진이 키셋 API로 옮긴 뒤 false로 바꾼다).
     */
    @Transactional(readOnly = true)
    public WikiImportResponses.PageView page(long pageId, boolean includeAttachments) {
        Page page = requirePage(pageId);
        List<WikiImportResponses.AttachmentView> files = !includeAttachments ? List.of()
                : attachmentRows.findByPageId(pageId).stream()
                .filter(a -> a.getLifecycleStatus() == AttachmentLifecycleStatus.CONFIRMED)
                .map(a -> new WikiImportResponses.AttachmentView(a.getId(), a.getFilename(),
                        a.getChecksumSha256()))
                .toList();
        List<String> names = labels.findByPageIdOrderByName(pageId).stream()
                .map(label -> label.getName())
                .toList();
        return new WikiImportResponses.PageView(page.getId(), page.getSpaceId(), page.getParentId(),
                page.getTitle(), page.getType(), page.getContent().length(), page.getVersion(),
                page.getSortOrder(), page.getImportKey(), names, files,
                commentRows.countByPageId(pageId),
                attachmentRows.countByPageIdAndLifecycleStatus(pageId, AttachmentLifecycleStatus.CONFIRMED));
    }

    @Transactional(readOnly = true)
    public WikiImportResponses.PageMatches pagesByTitle(long spaceId, String title) {
        requireSpace(spaceId);
        if (title == null || title.isBlank()) {
            return new WikiImportResponses.PageMatches(List.of());
        }
        return new WikiImportResponses.PageMatches(
                pages.findBySpaceIdAndTitleIgnoringCase(spaceId, title).stream()
                        .map(p -> new WikiImportResponses.PageMatch(p.getId(), p.getTitle(), p.getType()))
                        .toList());
    }

    @Transactional(readOnly = true)
    public WikiImportResponses.SpaceView space(long spaceId) {
        Space space = requireSpace(spaceId);
        return new WikiImportResponses.SpaceView(space.getId(), space.getKey(), space.getName());
    }

    // ── 내부 ──

    /**
     * 지난 버전을 원본 순서로 눕힌다. version이 오면 그것으로 정렬하고(원본 목록이 최신부터일 수
     * 있다), 없으면 받은 순서를 믿는다 — 여기서 순서가 뒤집히면 이력이 거꾸로 읽힌다.
     */
    private static List<ImportedRevision> history(List<WikiImportRequests.Revision> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<WikiImportRequests.Revision> ordered = new ArrayList<>(raw);
        if (ordered.stream().allMatch(r -> r.version() != null)) {
            ordered.sort(Comparator.comparingInt(WikiImportRequests.Revision::version));
        }
        return ordered.stream()
                .map(r -> new ImportedRevision(r.title(), text(r.content()), r.editorId(),
                        r.editorName(), r.changeNote(), r.savedAt()))
                .toList();
    }

    private static List<RestrictionPrincipal> principals(List<RestrictionPrincipal> raw) {
        if (raw == null) {
            return List.of();
        }
        // 타입 문자열은 여기서 검증한다 — 저장 직전에 터지면 절반만 걸린 제한이 남는다.
        raw.forEach(RestrictionPrincipal::toType);
        return raw;
    }

    /** 같은 키의 살아 있는 문서(휴지통 행은 @SQLRestriction이 뺀다 — 부분 유니크 인덱스와 같은 범위). */
    private Optional<WikiImportResponses.PageWritten> existingByKey(String importKey) {
        if (importKey == null) {
            return Optional.empty();
        }
        return pages.findByImportKey(importKey)
                .map(page -> new WikiImportResponses.PageWritten(page.getId(), page.getVersion(),
                        WikiImportResponses.PageWritten.EXISTING, List.of()));
    }

    private Page requirePage(long pageId) {
        return pages.findById(pageId)
                .orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
    }

    private Space requireSpace(long spaceId) {
        return spaces.findById(spaceId)
                .orElseThrow(() -> new NotFoundException("스페이스 없음: " + spaceId));
    }

    /** 본문 없음과 빈 본문은 같다 — 폴더처럼 내용이 없는 문서도 옮겨야 한다. */
    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static <T> T required(T value, String field) {
        if (value == null || (value instanceof String s && s.isBlank())) {
            throw new IllegalArgumentException(field + "은(는) 필수입니다");
        }
        return value;
    }
}
