package com.platform.wikibackend.importapi.dto;

import com.platform.wikibackend.domain.PageType;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 내부 import API의 응답 본문 모음(W29 X1, 설계 §2).
 * 계약 예시는 `src/test/resources/fixtures/import-api/`에 있다.
 */
public final class WikiImportResponses {

    private WikiImportResponses() {
    }

    /**
     * 쓰기 과정의 손실 한 건. 엔진이 자기 보고서에 옮겨 적는다 — 여기서 버리면 "옮겼는데
     * 제목이 잘렸다"를 아무도 모른다. sourcePath는 엔진이 이미 알고 있어(자기가 보낸 항목이다)
     * 싣지 않는다.
     */
    public record Issue(String severity, String code) {
    }

    /**
     * POST /pages, PUT /pages/{id}.
     *
     * outcome: CREATED(새로 만들었다) / EXISTING(같은 importKey의 문서가 이미 있어 그대로
     * 돌려준다 — 아무것도 쓰지 않았다) / UPDATED(재이관으로 새 리비전을 쌓았다). 엔진이 자기
     * 원장에 "이번 실행에서 실제로 무엇이 일어났는가"를 적을 때 쓴다.
     */
    public record PageWritten(long pageId, int version, String outcome, List<Issue> issues) {

        public static final String CREATED = "CREATED";
        public static final String EXISTING = "EXISTING";
        public static final String UPDATED = "UPDATED";
    }

    /** PUT /pages/{id}/content — changed=false면 본문이 이미 같아 아무것도 하지 않았다. */
    public record ContentWritten(long pageId, int version, boolean changed) {
    }

    /** PUT /pages/{id}/order */
    public record OrderWritten(long pageId, long sortOrder, boolean changed) {
    }

    /**
     * POST /pages/{id}/attachments.
     *
     * outcome: CREATED(새 첨부) / NEW_VERSION(같은 이름·다른 내용 → 같은 id로 갈아끼움) /
     * UNCHANGED(같은 이름·같은 checksum → 아무것도 하지 않음). 본문 참조가 첨부 id로 걸리므로
     * 갈아끼우기가 새 행을 만드는 것보다 안전하다(W23 규칙 그대로).
     *
     * sizeBytes·sha256은 위키가 실제로 저장한 내용의 크기·지문이다(WIKI-2) — 엔진은 원본 선언값과 대조해
     * 검증을 끝낸다(C-7). UNCHANGED면 이미 있던 첨부의 값이다.
     */
    public record AttachmentRegistered(long attachmentId, String inlineUrl, String downloadUrl,
                                       String outcome, long sizeBytes, String sha256) {
    }

    /**
     * POST /pages/{id}/comments. outcome: CREATED / EXISTING(같은 X-Import-Key로 이미 만든 댓글) /
     * DELETED(그 댓글을 사람이 지웠다 — 되살리지 않는다, commentId는 옛 id).
     */
    public record CommentWritten(Long commentId, String outcome) {
        public static final String CREATED = "CREATED";
        public static final String EXISTING = "EXISTING";
        public static final String DELETED = "DELETED";
        public static final String PARENT_NOT_FOUND = "PARENT_NOT_FOUND";
    }

    /** GET /comments/{id} — 재실행 때 "사람이 지운 댓글"을 가려내려고 존재만 확인한다. */
    public record CommentView(long commentId, long pageId, Long parentCommentId, Instant createdAt) {
    }

    /**
     * GET /pages/{id} — 이관 검증(VERIFY)이 읽는 요약. 본문은 길이만 준다.
     * attachmentCount는 확정 첨부 수다. ?includeAttachments=false면 attachments는 비어 있다(대용량 페이지는 키셋 API).
     */
    public record PageView(long pageId, long spaceId, Long parentId, String title, PageType type,
                           int contentLength, int version, long sortOrder, String importKey,
                           List<String> labels, List<AttachmentView> attachments,
                           long commentCount, long attachmentCount) {
    }

    public record AttachmentView(long id, String filename, String checksum) {
    }

    /** GET /spaces/{id}/pages?title= — 제목이 여럿에 걸리면 여러 건이 온다(엔진이 모호로 보고). */
    public record PageMatches(List<PageMatch> pages) {
    }

    public record PageMatch(long pageId, String title, PageType type) {
    }

    /** GET /spaces/{id} */
    public record SpaceView(long spaceId, String key, String name) {
    }

    // ── WIKI-2 W2: 업로드 세션 ──

    /**
     * 불투명 파트 대상(E-2.3). 엔진은 url의 뜻을 해석하지 않고 method·headers로 보낸다. proxy 모드의 url은
     * 위키 기준 상대경로라 엔진이 자기 설정의 위키 주소에 붙인다(응답이 준 절대 URL을 따라가지 않는 SSRF 규칙).
     * expiresAt은 presigned 모드에서만 값이 있다.
     */
    public record PartTarget(int partNumber, String method, String url, Map<String, String> headers,
                             Instant expiresAt) {
    }

    /**
     * POST/GET /uploads/{id}. targets는 아직 안 받은 파트 중 앞쪽 일부, receivedParts가 재개의 근거다.
     * uploadId가 null이면 세션 없이 끝난 경우다(같은 내용이 이미 있어 attachment.outcome=UNCHANGED).
     */
    public record UploadSession(String uploadId, long pageId, String filename, long sizeBytes, String sha256,
                                long partSizeBytes, int partCount, String mode, String status,
                                List<Integer> receivedParts, long receivedBytes, Instant expiresAt,
                                List<PartTarget> targets, AttachmentRegistered attachment, String failure) {
    }

    /** GET /uploads/{id}/parts?numbers= */
    public record PartTargets(String uploadId, List<PartTarget> targets) {
    }

    /** PUT /uploads/{id}/parts/{n} */
    public record PartReceived(String uploadId, int partNumber, long sizeBytes, String sha256, String etag,
                               long receivedBytes) {
    }

    /**
     * GET /storage-info — 저장소 좌표·자격증명은 싣지 않는다. uploadModes·defaultUploadMode·uploadModeReason은
     * 위키의 presign 왕복 프로브 결과다(UploadModeResolver) — proxy로 강등됐으면 그 사유가 reason에 있다.
     */
    public record StorageInfo(String writeBackend, boolean emulator, boolean multipart, List<String> uploadModes,
                              String defaultUploadMode, String uploadModeReason, Instant uploadModeCheckedAt,
                              String presignOrigin, long presignTtlSeconds, long maxAttachmentBytes, long rawMaxBytes,
                              long partSizeBytes, long minPartSizeBytes, long maxPartSizeBytes, int maxParts,
                              long sessionTtlSeconds, int importConcurrency, int revisionKeepCount,
                              Long usableBytes) {
    }

    // ── WIKI-2 W3 ──

    /** POST /pages/{id}/revisions:batch */
    public record RevisionBatchWritten(long pageId, List<RevisionResult> results) {
    }

    public record RevisionResult(int position, String outcome) {
        public static final String CREATED = "CREATED";
        public static final String EXISTING = "EXISTING";
    }

    /** POST /pages/{id}/comments:batch */
    public record CommentBatchWritten(long pageId, List<CommentResult> results) {
    }

    public record CommentResult(String importKey, Long commentId, String outcome) {
    }

    /** POST /pages:exists */
    public record PagesExist(List<Long> existing, Map<String, Long> byImportKey) {
    }

    /** GET /pages/{id}/attachments?after= — nextAfter가 null이면 마지막 페이지. */
    public record AttachmentPage(List<AttachmentItem> attachments, Long nextAfter) {
    }

    public record AttachmentItem(long id, String filename, String checksum, long sizeBytes, String contentType) {
    }

    /** POST /spaces */
    public record SpaceWritten(long spaceId, String key, String name, String outcome, boolean adminGranted) {
        public static final String CREATED = "CREATED";
        public static final String EXISTING = "EXISTING";
    }

    /** GET /spaces/{id}/stats — 휴지통 문서와 딸린 것은 세지 않는다. */
    public record SpaceStats(long spaceId, long pageCount, long importedPageCount, long attachmentCount,
                             long attachmentBytes, long commentCount, long revisionCount, long openUploadSessions) {
    }

    /** POST /pages/{id}/move — outcome MOVED / UNCHANGED(이미 그 부모·그 자리). position은 0부터, sortOrder는 1부터. */
    public record PageMoved(long pageId, Long parentId, int position, long sortOrder, int version, String outcome) {
    }

    /** POST /pages/{id}/trash — outcome TRASHED / ALREADY_TRASHED. trashedIds는 루트 먼저(cascade면 하위 포함). */
    public record PageTrashed(long pageId, String outcome, List<Long> trashedIds, List<Long> promotedIds) {
    }

    /** GET /spaces/{id}/imported-pages — 대조용 키셋(살아 있는 이관 문서, id 오름차순). */
    public record ImportedPages(List<ImportedPageItem> pages, Long nextAfter) {
    }

    public record ImportedPageItem(long pageId, String importKey, Long parentId, String title, PageType type,
                                   int version, Instant updatedAt) {
    }

    /** GET /spaces/{id}/imported-attachments — 대조용 키셋(원장에 키가 있는 확정 첨부, 첨부 id 오름차순). */
    /** 다음 쪽은 after=nextAfter&afterOrigin=nextAfterOrigin(둘 다 null이면 마지막). 한 첨부에 키가 여럿이면 행도 여럿이다. */
    public record ImportedAttachments(List<ImportedAttachmentItem> attachments, Long nextAfter, Long nextAfterOrigin) {
    }

    public record ImportedAttachmentItem(long attachmentId, long pageId, String importKey, String filename,
                                         long sizeBytes, String sha256) {
    }

    /** POST /spaces/{id}/reindex — 202. */
    public record ReindexQueued(long spaceId, long pageCount, long attachmentCount, String status) {
    }
}
