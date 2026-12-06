package com.platform.wikibackend.attachment;

import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.event.RecordingEventPublisher;
import com.platform.wikibackend.permission.FakePermissionClient;
import com.platform.wikibackend.permission.WikiAction;
import com.platform.wikibackend.repository.AttachmentRepository;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.core.io.Resource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.platform.wikibackend.TestPages;

import static com.platform.wikibackend.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@ActiveProfiles("test")
class AttachmentTest {

    @Autowired WebApplicationContext context;
    @Autowired SpaceRepository spaces;
    @Autowired PageRepository pages;
    @Autowired AttachmentRepository attachments;
    @Autowired LocalFileStorage localStorage;
    @Autowired AttachmentReconciliationService reconciliation;
    @Autowired FakePermissionClient perms;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired RecordingEventPublisher events;
    MockMvc mvc;

    long pageId;
    static final long EDITOR = 1L;
    static final long VIEWER = 2L;

    @BeforeEach
    void setup() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        attachments.deleteAll();
        TestPages.deleteAll(jdbc);
        spaces.deleteAll();
        perms.reset();
        events.reset();
        Space s = spaces.save(Space.of("dev", "개발", null, EDITOR));
        perms.allow(EDITOR, s.getId(), WikiAction.VIEW);
        perms.allow(EDITOR, s.getId(), WikiAction.EDIT);
        perms.allow(VIEWER, s.getId(), WikiAction.VIEW);
        String body = mvc.perform(post("/api/wiki/pages").with(asUser(EDITOR, "Alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spaceId\":" + s.getId() + ",\"parentId\":null,\"title\":\"t\",\"content\":\"c\"}"))
                .andReturn().getResponse().getContentAsString();
        pageId = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
    }

    private static final byte[] PNG_BYTES = new byte[]{
            (byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4
    };

    private MockMultipartFile png() {
        return new MockMultipartFile("file", "스크린샷.png", "image/png", PNG_BYTES);
    }

    private long uploadPending(String filename) throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", filename, "image/png", PNG_BYTES);
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments")
                        .file(file).param("pending", "true")
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
    }

    @Test
    void EDIT_사용자만_업로드할_수_있고_이벤트가_발행된다() throws Exception {
        mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(VIEWER, "Bob")))
                .andExpect(status().isForbidden());

        mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.filename").value("스크린샷.png"))
                .andExpect(jsonPath("$.contentType").value("image/png"))
                .andExpect(jsonPath("$.checksumSha256", matchesPattern("[0-9a-f]{64}")));

        assertThat(events.events).anyMatch(e -> e.hasAttachmentAdded());
    }

    @Test
    void 에디터_pending_업로드는_본문_저장_뒤에만_확정된다() throws Exception {
        long id = uploadPending("pending.png");
        assertThat(attachments.findById(id).orElseThrow().getLifecycleStatus())
                .isEqualTo(AttachmentLifecycleStatus.PENDING);
        assertThat(events.events).noneMatch(e -> e.hasAttachmentAdded());

        mvc.perform(post("/api/wiki/pages/" + pageId + "/attachments/confirm")
                        .with(asUser(EDITOR, "Alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attachmentIds\":[" + id + "]}"))
                .andExpect(status().isBadRequest());

        String durableUrl = "/api/wiki/attachments/" + id + "/inline";
        mvc.perform(put("/api/wiki/pages/" + pageId)
                        .with(asUser(EDITOR, "Alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"content\":\"![pending](" + durableUrl
                                + ")\",\"parentId\":null,\"expectedVersion\":1}"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/wiki/pages/" + pageId + "/attachments/confirm")
                        .with(asUser(EDITOR, "Alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attachmentIds\":[" + id + "]}"))
                .andExpect(status().isNoContent());

        var confirmed = attachments.findById(id).orElseThrow();
        assertThat(confirmed.getLifecycleStatus()).isEqualTo(AttachmentLifecycleStatus.CONFIRMED);
        assertThat(confirmed.getConfirmedAt()).isNotNull();
        assertThat(events.events).anyMatch(e -> e.hasAttachmentAdded()
                && e.getAttachmentAdded().getAttachmentId() == id);
    }

    @Test
    void reconciliation은_참조된_pending을_살리고_고아만_삭제한다() throws Exception {
        long referencedId = uploadPending("referenced.png");
        long orphanId = uploadPending("orphan.png");
        var orphan = attachments.findById(orphanId).orElseThrow();
        Resource orphanResource = localStorage.open(
                orphan.getStorageBucket(), orphan.getStorageKey(), orphan.getStorageVersion());
        assertThat(orphanResource.exists()).isTrue();

        String durableUrl = "/api/wiki/attachments/" + referencedId + "/inline";
        mvc.perform(put("/api/wiki/pages/" + pageId)
                        .with(asUser(EDITOR, "Alice"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"t\",\"content\":\"![kept](" + durableUrl
                                + ")\",\"parentId\":null,\"expectedVersion\":1}"))
                .andExpect(status().isOk());
        events.reset();

        var result = reconciliation.reconcileExpired(java.time.Instant.now().plusSeconds(60), 100);

        assertThat(result.examined()).isEqualTo(2);
        assertThat(result.confirmed()).isEqualTo(1);
        assertThat(result.deleted()).isEqualTo(1);
        assertThat(attachments.findById(referencedId).orElseThrow().getLifecycleStatus())
                .isEqualTo(AttachmentLifecycleStatus.CONFIRMED);
        assertThat(attachments.findById(orphanId)).isEmpty();
        assertThat(orphanResource.exists()).isFalse();
        assertThat(events.events).anyMatch(e -> e.hasAttachmentAdded()
                && e.getAttachmentAdded().getAttachmentId() == referencedId);
    }

    @Test
    void pending_업로드_취소는_추가되지_않은_첨부의_삭제_이벤트를_내지_않는다() throws Exception {
        long id = uploadPending("cancelled.png");
        events.reset();

        mvc.perform(delete("/api/wiki/attachments/" + id).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());

        assertThat(events.events).noneMatch(e -> e.hasAttachmentAdded() || e.hasAttachmentDeleted());
    }

    @Test
    void 다운로드는_원본_바이트와_attachment_헤더를_준다() throws Exception {
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(EDITOR, "Alice")))
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);

        mvc.perform(get("/api/wiki/attachments/" + id).with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(content().bytes(PNG_BYTES));
    }

    @Test
    void 인라인_이미지는_VIEW_권한과_보안_헤더를_요구한다() throws Exception {
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(EDITOR, "Alice")))
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);

        mvc.perform(get("/api/wiki/attachments/" + id + "/inline").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("inline")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().string("Cache-Control", "private, max-age=60, no-transform"))
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(PNG_BYTES));

        mvc.perform(get("/api/wiki/attachments/" + id + "/inline").with(asUser(99L, "Mallory")))
                .andExpect(status().isForbidden());
    }

    /**
     * CSP sandbox는 응답이 <b>문서로 열릴 때</b>(주소창·iframe)만 효과가 있다 — 스크립트·폼·같은 오리진 권한을 뺏는다.
     * 본문 {@code <img>}·{@code <video>}로 쓰이는 서브리소스에는 적용되지 않으므로 이미지 인라인은 바이트·타입이
     * 그대로 나가야 한다(프론트는 인증 fetch → Blob으로 그린다). 헤더가 이미지 응답을 막지 않는다는 것을 고정한다.
     */
    @Test
    void 인라인_응답은_CSP_sandbox를_걸되_이미지는_그대로_나간다() throws Exception {
        long id = uploadConfirmed(png());

        mvc.perform(get("/api/wiki/attachments/" + id + "/inline").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", "sandbox"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().longValue("Content-Length", PNG_BYTES.length))
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(PNG_BYTES));
    }

    private static final byte[] MP4_BYTES = mp4Bytes();

    private static byte[] mp4Bytes() {
        byte[] head = AttachmentMediaTypesTest.mp4("isom");
        byte[] all = java.util.Arrays.copyOf(head, 200);
        for (int i = head.length; i < all.length; i++) all[i] = (byte) i;
        return all;
    }

    private long uploadConfirmed(MockMultipartFile file) throws Exception {
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(file)
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
    }

    @Test
    void 동영상은_시그니처로_판정돼_인라인되고_Range로_탐색할_수_있다() throws Exception {
        // 브라우저가 보낸 MIME은 무시한다 — 바이트가 MP4면 video/mp4
        MockMultipartFile video = new MockMultipartFile("file", "데모.mp4", "application/octet-stream", MP4_BYTES);
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(video)
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentType").value("video/mp4"))
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
        String inline = "/api/wiki/attachments/" + id + "/inline";

        mvc.perform(get(inline).with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Content-Security-Policy", "sandbox"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("inline")))
                .andExpect(content().contentType("video/mp4"))
                .andExpect(content().bytes(MP4_BYTES));

        mvc.perform(get(inline).header("Range", "bytes=10-19").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 10-19/200"))
                .andExpect(header().longValue("Content-Length", 10))
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Content-Security-Policy", "sandbox"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
                .andExpect(content().contentType("video/mp4"))
                .andExpect(content().bytes(java.util.Arrays.copyOfRange(MP4_BYTES, 10, 20)));

        // 열린 끝 — 끝까지
        mvc.perform(get(inline).header("Range", "bytes=190-").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 190-199/200"))
                .andExpect(content().bytes(java.util.Arrays.copyOfRange(MP4_BYTES, 190, 200)));

        // 끝이 파일을 넘으면 파일 끝으로 자른다
        mvc.perform(get(inline).header("Range", "bytes=195-9999").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 195-199/200"))
                .andExpect(content().bytes(java.util.Arrays.copyOfRange(MP4_BYTES, 195, 200)));

        // 접미 범위 — 마지막 N바이트
        mvc.perform(get(inline).header("Range", "bytes=-5").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 195-199/200"))
                .andExpect(content().bytes(java.util.Arrays.copyOfRange(MP4_BYTES, 195, 200)));

        // 파일 밖 — 416 + 전체 길이
        mvc.perform(get(inline).header("Range", "bytes=200-").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */200"))
                .andExpect(content().bytes(new byte[0]));
        mvc.perform(get(inline).header("Range", "bytes=-0").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */200"));

        // 다중 범위·형식 오류는 무시하고 전체(200) — RFC 9110이 허용하는 동작
        for (String ignored : new String[]{"bytes=0-1,5-6", "bytes=9-3", "items=0-1", "bytes=abc"}) {
            mvc.perform(get(inline).header("Range", ignored).with(asUser(VIEWER, "Bob")))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("Content-Range"))
                    .andExpect(content().bytes(MP4_BYTES));
        }

        // If-Range는 검증할 ETag·Last-Modified를 주지 않으므로 전체를 준다
        mvc.perform(get(inline).header("Range", "bytes=0-1").header("If-Range", "\"x\"").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(content().bytes(MP4_BYTES));

        // 권한은 Range 처리보다 먼저다
        mvc.perform(get(inline).header("Range", "bytes=0-1").with(asUser(99L, "Mallory")))
                .andExpect(status().isForbidden());
    }

    @Test
    void 오디오도_인라인되고_허용_밖_형식은_Range가_있어도_415다() throws Exception {
        byte[] mp3 = AttachmentMediaTypesTest.concat(AttachmentMediaTypesTest.ascii("ID3"), new byte[40]);
        long audio = uploadConfirmed(new MockMultipartFile("file", "녹음.mp3", "audio/mpeg", mp3));
        mvc.perform(get("/api/wiki/attachments/" + audio + "/inline").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(content().contentType("audio/mpeg"))
                .andExpect(header().string("Content-Security-Policy", "sandbox"));

        long html = uploadConfirmed(new MockMultipartFile("file", "a.mp4", "video/mp4",
                "<html><script>alert(1)</script>".getBytes()));
        mvc.perform(get("/api/wiki/attachments/" + html + "/inline").header("Range", "bytes=0-3")
                        .with(asUser(VIEWER, "Bob")))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error").value("인라인 표시를 허용하지 않는 첨부 형식입니다"));
    }

    @Test
    void 다운로드와_지난_버전_다운로드도_Range를_지원하고_attachment를_유지한다() throws Exception {
        long id = uploadConfirmed(new MockMultipartFile("file", "clip.mp4", "video/mp4", MP4_BYTES));

        mvc.perform(get("/api/wiki/attachments/" + id).header("Range", "bytes=0-7").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 0-7/200"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(content().bytes(java.util.Arrays.copyOf(MP4_BYTES, 8)));
        mvc.perform(get("/api/wiki/attachments/" + id).with(asUser(VIEWER, "Bob")))
                .andExpect(status().isOk())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(content().bytes(MP4_BYTES));

        // 같은 이름 재업로드 → v1이 지난 버전이 된다
        uploadConfirmed(new MockMultipartFile("file", "clip.mp4", "video/mp4", PNG_BYTES));
        mvc.perform(get("/api/wiki/attachments/" + id + "/versions/1").header("Range", "bytes=-4")
                        .with(asUser(VIEWER, "Bob")))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 196-199/200"))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment")))
                .andExpect(content().bytes(java.util.Arrays.copyOfRange(MP4_BYTES, 196, 200)));
    }

    @Test
    void 브라우저_MIME을_신뢰하지_않고_파일_시그니처로_판정한다() throws Exception {
        MockMultipartFile lyingPng = new MockMultipartFile(
                "file", "actually.png", "text/html", PNG_BYTES);

        mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(lyingPng)
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentType").value("image/png"));
    }

    @Test
    void HTML을_이미지로_위장해도_인라인_실행되지_않는다() throws Exception {
        MockMultipartFile disguisedHtml = new MockMultipartFile(
                "file", "attack.png", "image/png", "<script>alert(1)</script>".getBytes());
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(disguisedHtml)
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.contentType").value("application/octet-stream"))
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);

        mvc.perform(get("/api/wiki/attachments/" + id + "/inline").with(asUser(VIEWER, "Bob")))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void 삭제하면_메타와_파일이_사라진다() throws Exception {
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(EDITOR, "Alice")))
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
        var meta = attachments.findById(id).orElseThrow();
        Resource stored = localStorage.open(meta.getStorageBucket(), meta.getStorageKey(), meta.getStorageVersion());
        assertThat(stored.exists()).isTrue();

        mvc.perform(delete("/api/wiki/attachments/" + id).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/wiki/attachments/" + id).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNotFound());
        assertThat(attachments.findByPageId(pageId)).isEmpty();
        assertThat(stored.exists()).isFalse();
    }

    /**
     * W21-1: 페이지 삭제는 휴지통 이동이라 첨부가 남는다 — 복원하면 이미지가 그대로 보여야 한다.
     * 첨부 객체가 실제로 사라지는 시점은 영구 삭제(ADMIN)다.
     */
    @Test
    void 페이지를_삭제해도_첨부는_남고_영구삭제에서_정리된다() throws Exception {
        mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                .with(asUser(EDITOR, "Alice"))).andExpect(status().isCreated());
        long spaceId = pages.findAnyById(pageId).orElseThrow().getSpaceId();

        mvc.perform(delete("/api/wiki/pages/" + pageId).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());
        assertThat(attachments.findByPageId(pageId)).isNotEmpty();

        perms.allow(EDITOR, spaceId, WikiAction.ADMIN);
        mvc.perform(delete("/api/wiki/pages/" + pageId + "/purge").with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());

        assertThat(attachments.findByPageId(pageId)).isEmpty();
    }

    /** 영구 삭제 권한(ADMIN)이 없으면 휴지통에서 지울 수 없다 — 삭제 권한과 분리하는 것이 요점. */
    @Test
    void EDIT만_있으면_영구삭제는_403이다() throws Exception {
        mvc.perform(delete("/api/wiki/pages/" + pageId).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());

        mvc.perform(delete("/api/wiki/pages/" + pageId + "/purge").with(asUser(EDITOR, "Alice")))
                .andExpect(status().isForbidden());
        assertThat(pages.findAnyById(pageId)).isPresent();
    }

    /** 첨부가 사라졌는데 색인에 남으면 검색 결과가 404로 이어진다(proto v0.3.0). */
    @Test
    void 첨부_단건_삭제는_AttachmentDeleted_이벤트를_낸다() throws Exception {
        String body = mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                        .with(asUser(EDITOR, "Alice")))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long id = com.jayway.jsonpath.JsonPath.parse(body).read("$.id", Long.class);
        events.reset();

        mvc.perform(delete("/api/wiki/attachments/" + id).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());

        assertThat(events.events).anyMatch(e -> e.hasAttachmentDeleted()
                && e.getAttachmentDeleted().getAttachmentId() == id
                && e.getAttachmentDeleted().getPageId() == pageId);
    }

    /**
     * 페이지·스페이스 삭제로 딸려 사라지는 첨부는 개별 이벤트를 내지 않는다 —
     * 상위 PageDeleted로 소비자가 함께 정리한다(큰 트리 삭제 시 스트림 폭주 방지).
     */
    @Test
    void 페이지_삭제로_딸려간_첨부는_개별_이벤트를_내지_않는다() throws Exception {
        mvc.perform(multipart("/api/wiki/pages/" + pageId + "/attachments").file(png())
                .with(asUser(EDITOR, "Alice"))).andExpect(status().isCreated());
        events.reset();

        mvc.perform(delete("/api/wiki/pages/" + pageId).with(asUser(EDITOR, "Alice")))
                .andExpect(status().isNoContent());

        assertThat(events.events).anyMatch(e -> e.hasPageDeleted());
        assertThat(events.events).noneMatch(e -> e.hasAttachmentDeleted());
    }
}
