package com.platform.wikibackend.importapi.dto;

import com.platform.wikibackend.domain.PageType;
import com.platform.wikibackend.permission.dto.RestrictionPrincipal;

import java.time.Instant;
import java.util.List;

/**
 * 내부 import API의 요청 본문 모음(W29 X1, 설계 §2).
 *
 * 한 파일에 모아 둔 이유는 이것이 **한 벌의 계약**이기 때문이다 — migration-service가 이 표를
 * 그대로 보고 가짜 위키 서버를 만든다. 파일이 흩어지면 필드 하나가 조용히 갈라진다.
 * 계약 예시는 `src/test/resources/fixtures/import-api/`에 있다.
 *
 * 모든 시각은 ISO-8601(오프셋 포함) 문자열이다. null 허용 필드는 "원본이 알려 주지 않았다"이지
 * "기본값을 써라"가 아니다 — 서버가 정하는 폴백은 각 필드 주석에 적는다.
 */
public final class WikiImportRequests {

    private WikiImportRequests() {
    }

    /**
     * POST /pages — 새 문서.
     *
     * authorId가 있으면 그 사람이 쓴 문서가 되고, 없으면 `X-Actor-Id`(잡 요청자)가 작성자로
     * 눕고 importedAuthorName·sourceUrl이 "이관됨 · {원본 이름}" 표시로 남는다(V36).
     * revisions가 오면 그 개수 k만큼 리비전 1..k를 깔고 현재본이 k+1이 된다.
     *
     * importKey는 멱등 키다(선택). 같은 키의 문서가 이미 있으면 새로 만들지 않고 그 문서를
     * 돌려준다(outcome=EXISTING) — 잡 재시도나 두 워커가 같은 항목을 집었을 때 원본 하나가
     * 문서 두 벌이 되는 것을 막는 최종 방어선이다. 형식은 엔진이 정하고 위키는 해석하지 않는다
     * (예: `confluence-dc:{instanceId}:{objectId}`).
     *
     * historySlots = k(WIKI-2)면 문서가 버전 k+1로 태어나고 리비전 1..k 자리를 비워 둔다 — 이력은
     * POST /pages/{id}/revisions:batch로 나눠 채운다(한 요청에 이력 전부를 싣지 않게, S-06). revisions와 함께 쓰지 않는다.
     */
    public record CreatePage(Long spaceId,
                             Long parentId,
                             String importKey,
                             PageType type,
                             String title,
                             String content,
                             Instant createdAt,
                             Instant updatedAt,
                             Long authorId,
                             String importedAuthorName,
                             String sourceUrl,
                             Integer sortOrder,
                             List<String> labels,
                             List<Revision> revisions,
                             Integer historySlots) {
    }

    /**
     * 지난 버전 하나. version은 **순서를 정할 때만** 쓰인다 — 실제 리비전 번호는 서버가 1부터
     * 다시 매긴다(원본 번호를 그대로 쓰면 우리 쪽 "현재 버전 = 리비전 최대 번호" 불변식이 깨진다).
     */
    public record Revision(Integer version,
                           String title,
                           String content,
                           Long editorId,
                           String editorName,
                           Instant savedAt,
                           String changeNote) {
    }

    /**
     * PUT /pages/{id} — 재이관. 새 리비전 1건이 쌓이고 updatedAt은 원본 것으로 되돌아간다.
     *
     * sourceUrl은 §2 표에 없는 선택 필드다. 넣지 않으면 재이관 때 미대조 문서의 원본 주소가
     * 지워진다(작성자 표시가 이름만 남아 확인할 길이 사라진다).
     */
    public record ReimportPage(String title,
                               String content,
                               Instant updatedAt,
                               Long editorId,
                               String editorName,
                               String changeNote,
                               String sourceUrl,
                               List<String> labels) {
    }

    /**
     * PUT /pages/{id}/content — 본문만 교체.
     *
     * bumpVersion=false(기본)면 버전을 올리지 않고 현재 리비전 본문까지 함께 눌러 이력과
     * 현재를 일치시킨다(첨부 URL fixup). true면 changeNote를 단 새 리비전이 쌓인다(링크 정리).
     */
    /**
     * expectedVersion(선택, WIKI-2): 엔진이 이 본문을 만들 때 본 문서 버전. 본문이 이미 같으면 버전과 무관하게 no-op(재전송 멱등)이고,
     * 다르면서 현재 버전이 이 값과 다르면 409 — 그 사이 사람·공동 편집이 고친 본문을 덮지 않는다. 비우면 예전처럼 검사 없이 쓴다.
     */
    public record RewriteContent(String content, Boolean bumpVersion, String changeNote, Integer expectedVersion) {
    }

    /** PUT /pages/{id}/order — 형제 순번만. 본문이 그대로라 리비전도 색인 이벤트도 없다. */
    public record Reorder(Integer sortOrder) {
    }

    /**
     * POST /pages/{id}/comments — 원본 댓글.
     *
     * authorId가 있으면 그 사람의 댓글이 되고, 없으면 `X-Actor-Id`가 작성자로 눕고 authorName이
     * 표시 이름 스냅샷으로 남는다. 알림도 자동 구독도 없다.
     */
    public record CreateComment(Long parentCommentId,
                                Long authorId,
                                String authorName,
                                String body,
                                Instant createdAt) {
    }

    /**
     * PUT /pages/{id}/restrictions — 페이지 제한 통째 교체.
     *
     * 권한 검사·감사·자기 잠금 방지가 없다. fail-closed(대조 실패 시 요청자 단독) 판단은 이미
     * 엔진이 끝낸 상태로 온다 — 위키는 받은 목록을 그대로 건다.
     */
    public record ReplaceRestrictions(List<RestrictionPrincipal> view, List<RestrictionPrincipal> edit) {
    }

    // ── WIKI-2 W2: 업로드 세션 ──

    /**
     * POST /uploads — 대형 첨부 업로드 세션 열기. sha256은 원본 전체의 지문(엔진이 원본 선언값 또는 읽으며
     * 계산한 값)이고, complete 때 위키가 실제 바이트와 대조한다. partSizeBytes는 제안값이다(위키가 확정).
     * uploadMode(선택): "proxy"면 presigned가 가능해도 위키 중계로 연다(엔진이 저장소에 닿지 않을 때). "presigned"를
     * 요청해도 위키 판정(storage-info)이 proxy면 proxy로 연다 — 응답의 mode가 실제 값이다. 비우면 위키 기본값.
     */
    public record BeginUpload(Long pageId, String filename, String contentType, Long sizeBytes, String sha256,
                              Long partSizeBytes, String uploadMode) {
    }

    /** POST /uploads/{id}/complete — parts는 선택. 오면 위키 기록과 대조한다. */
    public record CompleteUpload(List<CompletedPartRef> parts) {
    }

    public record CompletedPartRef(Integer partNumber, String sha256, String etag) {
    }

    // ── WIKI-2 W3 ──

    /** POST /pages/{id}/revisions:batch — position은 1..historySlots. */
    public record RevisionBatch(List<HistoryRevision> revisions) {
    }

    public record HistoryRevision(Integer position, String title, String content, Long editorId,
                                  String editorName, Instant savedAt, String changeNote) {
    }

    /** POST /pages/{id}/comments:batch — importKey 필수, 순서대로 처리한다. */
    public record CommentBatch(List<BatchComment> comments) {
    }

    public record BatchComment(String importKey, Long parentCommentId, String parentImportKey, Long authorId,
                               String authorName, String body, Instant createdAt) {
    }

    /** POST /pages:exists — 각 목록 ≤ 500. */
    public record PagesExist(List<Long> ids, List<String> importKeys) {
    }

    /**
     * POST /pages/{id}/trash — 원본 삭제 전파(W6). expectedImportKey가 오면 문서의 키와 같아야 한다. cascade=true면 하위도
     * 함께(사람이 만든 하위가 있으면 409), 기본은 하위를 부모 자리로 올린다.
     */
    public record TrashPage(String expectedImportKey, Boolean cascade) {
    }

    /**
     * POST /pages/{id}/move — 델타의 문서 이동(E-2.11). parentId null = 스페이스 루트. position은 새 부모 형제 목록(옮기는 문서 제외)의
     * 0부터 자리(null = 같은 부모면 제자리, 아니면 맨 뒤). expectedVersion(선택)이 현재 버전과 다르면 409.
     */
    public record MovePage(Long parentId, Integer position, Long expectedVersion) {
    }

    /** POST /spaces — 키 멱등. */
    public record CreateSpace(String key, String name, String description) {
    }
}
