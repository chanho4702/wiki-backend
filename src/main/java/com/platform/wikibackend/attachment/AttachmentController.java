package com.platform.wikibackend.attachment;

import com.platform.wikibackend.attachment.dto.AttachmentResponse;
import com.platform.wikibackend.attachment.dto.ConfirmAttachmentsRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;

import static com.platform.wikibackend.space.SpaceController.userId;

@Tag(name = "Attachments", description = "페이지 첨부 파일의 업로드·목록·내려받기와 버전 관리.")
@RestController
@RequiredArgsConstructor
public class AttachmentController {

    private final AttachmentService service;

    @Operation(summary = "페이지에 첨부 파일을 올린다")
    @PostMapping("/api/wiki/pages/{pageId}/attachments")
    @ResponseStatus(HttpStatus.CREATED)
    public AttachmentResponse upload(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "페이지 ID") @PathVariable Long pageId,
                                     @Parameter(description = "올릴 파일(multipart/form-data)")
                                     @RequestParam("file") MultipartFile file,
                                     @Parameter(description = "본문 저장 전 에디터가 먼저 올리는 임시 첨부. confirm 전까지 정리 대상이다")
                                     @RequestParam(name = "pending", defaultValue = "false") boolean pending) {
        return service.upload(userId(jwt), pageId, file, pending);
    }

    /** 페이지 저장 뒤 본문에 남은 에디터 업로드를 장기 보존 대상으로 확정한다. */
    @Operation(summary = "에디터가 먼저 올린 임시 첨부를 본문 저장 뒤 확정한다")
    @PostMapping("/api/wiki/pages/{pageId}/attachments/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "페이지 ID") @PathVariable Long pageId,
                        @RequestBody ConfirmAttachmentsRequest request) {
        service.confirm(userId(jwt), pageId, request.attachmentIds());
    }

    @Operation(summary = "페이지의 첨부 목록을 조회한다")
    @GetMapping("/api/wiki/pages/{pageId}/attachments")
    public List<AttachmentResponse> list(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "페이지 ID") @PathVariable Long pageId) {
        return service.list(userId(jwt), pageId);
    }

    /** Content-Disposition attachment 고정 — 브라우저 인라인 실행(XSS) 차단(스펙). */
    @Operation(summary = "첨부를 내려받는다 — 브라우저 인라인 실행은 막는다")
    @ApiResponse(responseCode = "200", description = "첨부 파일 내용. Content-Type은 첨부의 실제 타입이다",
            content = @Content(mediaType = "application/octet-stream",
                    schema = @Schema(type = "string", format = "binary")))
    @GetMapping("/api/wiki/attachments/{id}")
    public ResponseEntity<Resource> download(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "첨부 ID") @PathVariable Long id,
                                             @Parameter(description = "부분 요청(단일 범위, 예: bytes=0-1023) — 206/416") @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
                                             @Parameter(hidden = true) @RequestHeader(value = HttpHeaders.IF_RANGE, required = false) String ifRange) {
        return serve(service.download(userId(jwt), id), range, ifRange, "attachment", new HttpHeaders());
    }

    /** 지난 버전 목록 — 최신이 먼저. 현재 내용은 목록에 없다(첨부 자체가 곧 현재다). */
    @Operation(summary = "첨부의 지난 버전 목록을 최신순으로 조회한다")
    @GetMapping("/api/wiki/attachments/{id}/versions")
    public List<com.platform.wikibackend.attachment.dto.AttachmentVersionResponse> versions(
            @AuthenticationPrincipal Jwt jwt, @Parameter(description = "첨부 ID") @PathVariable Long id) {
        return service.versions(userId(jwt), id);
    }

    /** 지난 버전 내려받기 — 미리보기는 주지 않는다(옛 파일을 문서에 다시 심을 이유가 없다). */
    @Operation(summary = "첨부의 지난 버전을 내려받는다")
    @ApiResponse(responseCode = "200", description = "그 버전의 파일 내용",
            content = @Content(mediaType = "application/octet-stream",
                    schema = @Schema(type = "string", format = "binary")))
    @GetMapping("/api/wiki/attachments/{id}/versions/{version}")
    public ResponseEntity<Resource> downloadVersion(@AuthenticationPrincipal Jwt jwt,
                                                    @Parameter(description = "첨부 ID") @PathVariable Long id,
                                                    @Parameter(description = "내려받을 지난 버전 번호(1부터)")
                                                    @PathVariable int version,
                                                    @Parameter(description = "부분 요청(단일 범위, 예: bytes=0-1023) — 206/416") @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
                                                    @Parameter(hidden = true) @RequestHeader(value = HttpHeaders.IF_RANGE, required = false) String ifRange) {
        return serve(service.downloadVersion(userId(jwt), id, version), range, ifRange, "attachment", new HttpHeaders());
    }

    /** 지난 버전을 현재로 되돌린다 — 되돌린 것도 새 버전으로 쌓인다. */
    @Operation(summary = "지난 버전을 현재 첨부로 되돌린다 — 되돌린 것도 새 버전으로 쌓인다")
    @PostMapping("/api/wiki/attachments/{id}/versions/{version}/restore")
    public com.platform.wikibackend.attachment.dto.AttachmentResponse restoreVersion(
            @AuthenticationPrincipal Jwt jwt, @Parameter(description = "첨부 ID") @PathVariable Long id,
            @Parameter(description = "현재로 되돌릴 지난 버전 번호") @PathVariable int version) {
        return service.restoreVersion(userId(jwt), id, version);
    }

    /**
     * 권한 확인 후 안전한 타입(래스터 이미지·PDF·동영상·오디오)만 인라인으로 제공한다(SVG/HTML 실행 차단).
     *
     * CSP sandbox: 응답이 문서로 열릴 때(주소창·iframe — PDF 뷰어, 미디어 뷰어)만 효과가 있고 스크립트·폼·같은
     * 오리진 권한을 뺏는다. 본문 {@code <img>}/{@code <video>}/{@code <audio>} 같은 서브리소스 로드에는 적용되지
     * 않는다(alm-backend 84a4db5와 같은 근거 — Chrome 내장 PDF 뷰어는 sandbox 응답도 렌더링).
     */
    @Operation(summary = "안전한 타입의 첨부만 인라인으로 표시한다 — 이미지·PDF·동영상·오디오, Range 지원")
    @ApiResponse(responseCode = "200", description = "첨부 파일 내용. 안전한 타입만 인라인으로 나간다",
            content = @Content(mediaType = "application/octet-stream",
                    schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "206", description = "Range 요청의 부분 내용(단일 범위). Content-Range가 붙는다",
            content = @Content(mediaType = "application/octet-stream",
                    schema = @Schema(type = "string", format = "binary")))
    @ApiResponse(responseCode = "416", description = "Range가 파일 밖을 가리킨다. Content-Range: bytes */전체길이",
            content = @Content)
    @ApiResponse(responseCode = "415", description = "허용되지 않는 미디어 타입",
            content = @Content(mediaType = "application/json",
                    schema = @Schema(ref = "#/components/schemas/PlatformError")))
    @GetMapping("/api/wiki/attachments/{id}/inline")
    public ResponseEntity<Resource> inline(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "첨부 ID") @PathVariable Long id,
                                           @Parameter(description = "부분 요청(단일 범위, 예: bytes=0-1023) — 206/416") @RequestHeader(value = HttpHeaders.RANGE, required = false) String range,
                                           @Parameter(hidden = true) @RequestHeader(value = HttpHeaders.IF_RANGE, required = false) String ifRange) {
        AttachmentService.DownloadItem item = service.inline(userId(jwt), id);
        HttpHeaders extra = new HttpHeaders();
        extra.set(HttpHeaders.CACHE_CONTROL, "private, max-age=60, no-transform");
        extra.set("Cross-Origin-Resource-Policy", "same-origin");
        extra.set("Content-Security-Policy", "sandbox");
        return serve(item, range, ifRange, "inline", extra);
    }

    /**
     * 권한 판정을 통과한 항목을 내려보낸다 — Range가 오면 그 구간만(206), 파일 밖이면 416, 무시할 Range면 전체(200).
     *
     * 바디는 정확히 {@link InputStreamResource}로 준다. Spring은 다른 Resource 타입에 Range를 직접 처리하는데
     * (전체 스트림을 앞에서부터 건너뛰며), 여기서 저장소 수준 부분 읽기로 이미 처리했으므로 끼어들지 않게 한다.
     * If-Range는 검증할 ETag·Last-Modified를 내보내지 않으므로 오면 Range를 무시하고 전체를 준다(RFC 9110 §13.1.5).
     */
    private ResponseEntity<Resource> serve(AttachmentService.DownloadItem item, String rangeHeader, String ifRange,
                                           String disposition, HttpHeaders extra) {
        long total = item.sizeBytes();
        ByteRange range = ByteRange.parse(ifRange != null ? null : rangeHeader, total);
        if (range == ByteRange.UNSATISFIABLE) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes */" + total)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .build();
        }
        String encoded = URLEncoder.encode(item.meta().getFilename(), StandardCharsets.UTF_8).replace("+", "%20");
        ResponseEntity.BodyBuilder response = (range == null ? ResponseEntity.ok() : ResponseEntity.status(HttpStatus.PARTIAL_CONTENT))
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition + "; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .headers(extra)
                .contentType(MediaType.parseMediaType(item.contentType()));
        if (range == null) {
            return response.contentLength(total).body(new InputStreamResource(service.openContent(item)));
        }
        return response
                .header(HttpHeaders.CONTENT_RANGE, "bytes " + range.start() + "-" + range.end() + "/" + total)
                .contentLength(range.length())
                .body(new InputStreamResource(service.openContent(item, range.start(), range.length())));
    }

    @Operation(summary = "첨부를 삭제한다")
    @DeleteMapping("/api/wiki/attachments/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt jwt, @Parameter(description = "첨부 ID") @PathVariable Long id) {
        service.delete(userId(jwt), id);
    }
}
