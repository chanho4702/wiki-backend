package com.platform.wikibackend.importapi;

import com.platform.wikibackend.config.InternalApi;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import io.swagger.v3.oas.annotations.Hidden;
import lombok.RequiredArgsConstructor;
import com.platform.wikibackend.importapi.upload.ImportUploadService;
import com.platform.wikibackend.page.PageMoveService;
import com.platform.wikibackend.page.TrashService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

/**
 * 이관 엔진(migration-service)이 부르는 내부 쓰기 API(W29 X1, 설계 §2).
 *
 * `/api/wiki/**`가 아니라 `/internal/**`인 것이 계약의 일부다 — 게이트웨이와 nginx가 이 접두를
 * 라우팅하지 않아 브라우저에서는 존재하지 않는 경로이고, 인증도 사용자 JWT가 아니라 공유 비밀
 * ({@link com.platform.common.security.InternalTokenFilter})이다. 공개 REST에 이관용 우회로를 뚫지 않기 위한 분리다.
 *
 * OpenAPI 문서에서는 감춘다(@Hidden) — 수집한 스펙은 프론트가 보는 공개 계약이고, 여기에
 * 내부 경로가 실리면 "쓸 수 있는 API"로 읽힌다.
 */
@Hidden
@RestController
@RequestMapping("/internal/wiki/import")
@RequiredArgsConstructor
public class WikiImportController {

    private final WikiImportService service;
    private final ImportUploadService uploads;
    private final ImportSpaceService spacesService;
    private final TrashService trash;
    private final PageMoveService moves;

    @PostMapping("/pages")
    public WikiImportResponses.PageWritten createPage(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                              required = false) String actor,
                                                      @RequestBody WikiImportRequests.CreatePage req) {
        return service.createPage(actorId(actor), req);
    }

    @PutMapping("/pages/{pageId}")
    public WikiImportResponses.PageWritten reimportPage(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                required = false) String actor,
                                                        @PathVariable long pageId,
                                                        @RequestBody WikiImportRequests.ReimportPage req) {
        return service.reimportPage(actorId(actor), pageId, req);
    }

    @PutMapping("/pages/{pageId}/content")
    public WikiImportResponses.ContentWritten rewriteContent(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                     required = false) String actor,
                                                             @PathVariable long pageId,
                                                             @RequestBody WikiImportRequests.RewriteContent req) {
        return service.rewriteContent(actorId(actor), pageId, req);
    }

    @PutMapping("/pages/{pageId}/order")
    public WikiImportResponses.OrderWritten reorder(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                            required = false) String actor,
                                                    @PathVariable long pageId,
                                                    @RequestBody WikiImportRequests.Reorder req) {
        actorId(actor); // 헤더 검증은 쓰기 경로에서 예외 없이 건다 — 감사 폴백이 없는 요청도 마찬가지다.
        return service.reorder(pageId, req);
    }

    /**
     * 첨부 한 건(multipart, 구버전 엔진 호환). multipart 상한은 일반 업로드와 같은 `spring.servlet.multipart`
     * 설정이다 — 큰 첨부는 raw(PUT …/attachments/raw)·업로드 세션(/uploads)을 쓴다(WIKI-2, 상한은 별도 설정).
     */
    @PostMapping("/pages/{pageId}/attachments")
    public WikiImportResponses.AttachmentRegistered registerAttachment(
            @RequestHeader(name = InternalApi.ACTOR_HEADER, required = false) String actor,
            @RequestHeader(name = InternalApi.IMPORT_KEY_HEADER, required = false) String importKey,
            @PathVariable long pageId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "filename", required = false) String filename,
            @RequestParam(name = "contentType", required = false) String contentType,
            @RequestParam(name = "checksum", required = false) String checksum,
            @RequestParam(name = "sourceVersion", required = false) String sourceVersion) {
        // contentType·sourceVersion은 받되 쓰지 않는다. 형식은 우리가 바이트에서 다시 판정하고
        // (인라인 허용 여부가 거기 걸린다), 원본 버전은 엔진의 원장에만 뜻이 있다.
        return service.registerAttachment(actorId(actor), pageId, file, filename, checksum, importKey);
    }

    /** 소형 첨부 raw 업로드(WIKI-2 E-2.2) — 본문이 곧 바이트다(multipart 아님). */
    @PutMapping("/pages/{pageId}/attachments/raw")
    public WikiImportResponses.AttachmentRegistered registerRawAttachment(
            @RequestHeader(name = InternalApi.ACTOR_HEADER, required = false) String actor,
            @RequestHeader(name = InternalApi.IMPORT_KEY_HEADER, required = false) String importKey,
            @RequestHeader(name = "X-Content-Sha256", required = false) String sha256,
            @RequestHeader(name = "X-Filename", required = false) String filename,
            @PathVariable long pageId,
            HttpServletRequest request) throws IOException {
        long actorId = actorId(actor);
        return service.registerRaw(actorId, pageId, filename, sha256, importKey, request.getContentLengthLong(),
                request.getInputStream());
    }

    // ── 대형 첨부 업로드 세션(WIKI-2 E-2.3) ──

    @PostMapping("/uploads")
    public ResponseEntity<WikiImportResponses.UploadSession> beginUpload(
            @RequestHeader(name = InternalApi.ACTOR_HEADER, required = false) String actor,
            @RequestHeader(name = InternalApi.IMPORT_KEY_HEADER, required = false) String importKey,
            @RequestBody WikiImportRequests.BeginUpload req) {
        ImportUploadService.Begun begun = uploads.begin(actorId(actor),
                ImportKeys.forWrite(importKey, InternalApi.IMPORT_KEY_HEADER), req);
        return ResponseEntity.status(begun.created() ? HttpStatus.CREATED : HttpStatus.OK).body(begun.view());
    }

    @GetMapping("/uploads/{uploadId}")
    public WikiImportResponses.UploadSession upload(@PathVariable String uploadId) {
        return uploads.view(uploadId);
    }

    @GetMapping("/uploads/{uploadId}/parts")
    public WikiImportResponses.PartTargets partTargets(@PathVariable String uploadId,
                                                       @RequestParam(name = "numbers") List<Integer> numbers,
                                                       @RequestParam(name = "mode", required = false) String mode) {
        return uploads.targets(uploadId, numbers, mode);
    }

    @PutMapping("/uploads/{uploadId}/parts/{partNumber}")
    public WikiImportResponses.PartReceived uploadPart(
            @RequestHeader(name = InternalApi.ACTOR_HEADER, required = false) String actor,
            @RequestHeader(name = "X-Part-Sha256", required = false) String partSha,
            @PathVariable String uploadId,
            @PathVariable int partNumber,
            HttpServletRequest request) throws IOException {
        actorId(actor);
        return uploads.uploadPart(uploadId, partNumber, request.getContentLengthLong(), partSha,
                request.getInputStream());
    }

    @PostMapping("/uploads/{uploadId}/complete")
    public ResponseEntity<WikiImportResponses.UploadSession> completeUpload(
            @RequestHeader(name = InternalApi.ACTOR_HEADER, required = false) String actor,
            @PathVariable String uploadId,
            @RequestBody(required = false) WikiImportRequests.CompleteUpload req) {
        actorId(actor);
        ImportUploadService.Completion done = uploads.complete(uploadId, req);
        return ResponseEntity.status(done.async() ? HttpStatus.ACCEPTED : HttpStatus.OK).body(done.view());
    }

    @DeleteMapping("/uploads/{uploadId}")
    public ResponseEntity<Void> abortUpload(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                    required = false) String actor,
                                            @PathVariable String uploadId) {
        actorId(actor);
        uploads.abort(uploadId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/storage-info")
    public WikiImportResponses.StorageInfo storageInfo() {
        return service.storageInfo();
    }

    @PostMapping("/pages/{pageId}/comments")
    public WikiImportResponses.CommentWritten createComment(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                    required = false) String actor,
                                                            @RequestHeader(name = InternalApi.IMPORT_KEY_HEADER,
                                                                    required = false) String importKey,
                                                            @PathVariable long pageId,
                                                            @RequestBody WikiImportRequests.CreateComment req) {
        return service.createComment(actorId(actor), pageId, req, importKey);
    }

    @PostMapping("/pages/{pageId}/comments:batch")
    public WikiImportResponses.CommentBatchWritten createComments(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                          required = false) String actor,
                                                                  @PathVariable long pageId,
                                                                  @RequestBody WikiImportRequests.CommentBatch req) {
        return service.createComments(actorId(actor), pageId, req);
    }

    @PostMapping("/pages/{pageId}/revisions:batch")
    public WikiImportResponses.RevisionBatchWritten writeRevisions(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                           required = false) String actor,
                                                                   @PathVariable long pageId,
                                                                   @RequestBody WikiImportRequests.RevisionBatch req) {
        actorId(actor);
        return service.writeRevisions(pageId, req);
    }

    @PostMapping("/pages:exists")
    public WikiImportResponses.PagesExist pagesExist(@RequestBody WikiImportRequests.PagesExist req) {
        return service.pagesExist(req);
    }

    @GetMapping("/pages/{pageId}/attachments")
    public WikiImportResponses.AttachmentPage attachments(@PathVariable long pageId,
                                                          @RequestParam(name = "after", required = false) Long after,
                                                          @RequestParam(name = "limit", required = false) Integer limit) {
        return service.attachmentPage(pageId, after, limit);
    }

    @GetMapping("/comments/{commentId}")
    public WikiImportResponses.CommentView comment(@PathVariable long commentId) {
        return service.comment(commentId);
    }

    @PutMapping("/pages/{pageId}/restrictions")
    public ResponseEntity<Void> replaceRestrictions(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                            required = false) String actor,
                                                    @PathVariable long pageId,
                                                    @RequestBody WikiImportRequests.ReplaceRestrictions req) {
        service.replaceRestrictions(actorId(actor), pageId, req);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/pages/{pageId}")
    public WikiImportResponses.PageView page(@PathVariable long pageId,
                                             @RequestParam(name = "includeAttachments", defaultValue = "true")
                                             boolean includeAttachments) {
        return service.page(pageId, includeAttachments);
    }

    @PostMapping("/spaces")
    public WikiImportResponses.SpaceWritten createSpace(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                required = false) String actor,
                                                        @RequestBody WikiImportRequests.CreateSpace req) {
        return spacesService.create(actorId(actor), req);
    }

    /** 델타의 문서 이동(WIKI-2, E-2.11) — 사용자 이동과 같은 구조 규칙, 권한 검사 없음, 같은 자리면 UNCHANGED. */
    @PostMapping("/pages/{pageId}/move")
    public WikiImportResponses.PageMoved movePage(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                          required = false) String actor,
                                                  @PathVariable long pageId,
                                                  @RequestBody WikiImportRequests.MovePage req) {
        long actorId = actorId(actor);
        PageMoveService.ImportedMove moved = moves.moveImported(actorId, pageId, req.parentId(), req.position(),
                req.expectedVersion());
        return new WikiImportResponses.PageMoved(moved.pageId(), moved.parentId(), moved.position(), moved.sortOrder(),
                moved.version(), moved.outcome());
    }

    /** 원본 삭제 전파(WIKI-2 W6, E-2.13) — 이관 문서만, 휴지통으로(복구 가능), 멱등. */
    @PostMapping("/pages/{pageId}/trash")
    public WikiImportResponses.PageTrashed trashPage(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                             required = false) String actor,
                                                     @PathVariable long pageId,
                                                     @RequestBody(required = false) WikiImportRequests.TrashPage req) {
        long actorId = actorId(actor);
        TrashService.ImportedTrash result = trash.trashImported(actorId, pageId,
                req == null ? null : req.expectedImportKey(), req != null && Boolean.TRUE.equals(req.cascade()));
        return new WikiImportResponses.PageTrashed(result.pageId(), result.outcome(), result.trashedIds(),
                result.promotedIds());
    }

    @GetMapping("/spaces/{spaceId}/imported-pages")
    public WikiImportResponses.ImportedPages importedPages(@PathVariable long spaceId,
                                                           @RequestParam(name = "after", required = false) Long after,
                                                           @RequestParam(name = "limit", required = false) Integer limit) {
        return spacesService.importedPages(spaceId, after, limit);
    }

    @GetMapping("/spaces/{spaceId}/imported-attachments")
    public WikiImportResponses.ImportedAttachments importedAttachments(
            @PathVariable long spaceId,
            @RequestParam(name = "after", required = false) Long after,
            @RequestParam(name = "afterOrigin", required = false) Long afterOrigin,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return spacesService.importedAttachments(spaceId, after, afterOrigin, limit);
    }

    @GetMapping("/spaces/{spaceId}/stats")
    public WikiImportResponses.SpaceStats spaceStats(@PathVariable long spaceId) {
        return spacesService.stats(spaceId);
    }

    @PostMapping("/spaces/{spaceId}/reindex")
    public ResponseEntity<WikiImportResponses.ReindexQueued> reindex(@RequestHeader(name = InternalApi.ACTOR_HEADER,
                                                                             required = false) String actor,
                                                                     @PathVariable long spaceId) {
        return ResponseEntity.accepted().body(spacesService.reindex(actorId(actor), spaceId));
    }

    @GetMapping("/spaces/{spaceId}/pages")
    public WikiImportResponses.PageMatches pagesByTitle(@PathVariable long spaceId,
                                                        @RequestParam(name = "title", required = false) String title) {
        return service.pagesByTitle(spaceId, title);
    }

    @GetMapping("/spaces/{spaceId}")
    public WikiImportResponses.SpaceView space(@PathVariable long spaceId) {
        return service.space(spaceId);
    }

    /**
     * 잡 요청자 id. 필터가 아니라 여기서 검증하는 이유: 토큰은 맞는데 헤더가 빠진 요청은 인증
     * 실패(403)가 아니라 잘못된 요청(400)이고, 그 구분이 엔진 쪽 디버깅에서 전부다.
     * 읽기 전용 조회는 요구하지 않는다 — 남길 기록도 폴백할 작성자도 없다.
     */
    private static long actorId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(InternalApi.ACTOR_HEADER + " 헤더가 필요합니다");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(InternalApi.ACTOR_HEADER + " 헤더는 숫자여야 합니다: " + raw);
        }
    }
}
