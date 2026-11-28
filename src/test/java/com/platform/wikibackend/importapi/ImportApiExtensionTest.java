package com.platform.wikibackend.importapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.proto.events.v1.EventEnvelope;
import com.platform.wikibackend.TestPages;
import com.platform.wikibackend.config.InternalApi;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.event.RecordingEventPublisher;
import com.platform.wikibackend.repository.AttachmentRepository;
import com.platform.wikibackend.repository.AttachmentVersionRepository;
import com.platform.wikibackend.repository.PageCommentRepository;
import com.platform.wikibackend.repository.PageRevisionRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * import API 확장(WIKI-2 W3, 계약 E-2.0·E-2.5~E-2.8) — 멱등 키·청크·배치 존재 확인·키셋·스페이스·색인 보류·벌크헤드.
 *
 * 2TB 이관에서 실패는 예외가 아니라 일상이다(응답 유실·재시도·노드 재기동). 그래서 여기서는 "같은 요청을 두 번
 * 보내도 결과가 하나"와 "위키가 넘치면 거절하고 기다리게 한다"를 고정한다.
 */
@SpringBootTest
@ActiveProfiles("test")
// 속성은 WikiImportApiTest와 똑같이 둔다(컨텍스트 하나 — ImportUploadApiTest 주석 참고). 벌크헤드 기본값 16·Retry-After 2.
@TestPropertySource(properties = "platform.wiki.internal-token=test-internal-token")
class ImportApiExtensionTest {

    private static final String BASE = "/internal/wiki/import";
    private static final String TOKEN = "test-internal-token";
    private static final long ACTOR = 42L;

    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired SpaceRepository spaces;
    @Autowired PageCommentRepository comments;
    @Autowired PageRevisionRepository revisions;
    @Autowired AttachmentRepository attachments;
    @Autowired AttachmentVersionRepository attachmentVersions;
    @Autowired RecordingEventPublisher events;
    @Autowired ImportBulkhead bulkhead;
    @Autowired WikiImportService service;
    @Autowired com.platform.wikibackend.repository.PageRepository pagesRepo;
    @Autowired com.platform.wikibackend.page.PageMoveService moves;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    MockMvc mvc;
    long spaceId;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.update("delete from import_upload_part");
        jdbc.update("delete from import_upload_session");
        jdbc.update("delete from import_origin");
        attachmentVersions.deleteAll();
        attachments.deleteAll();
        comments.deleteAll();
        revisions.deleteAll();
        TestPages.deleteAll(jdbc);
        spaces.deleteAll();
        spaceId = spaces.save(Space.of("EXT", "확장", null, ACTOR)).getId();
        events.reset();
    }

    // ── 이력 청크 ──

    @Test
    void historySlots로_만든_문서는_버전_k플러스1이고_batch가_빈_자리를_채우며_재전송은_EXISTING() throws Exception {
        long pageId = createWithSlots(3);
        assertThat(jdbc.queryForObject("select version from page where id = ?", Integer.class, pageId)).isEqualTo(4);
        assertThat(revisions.findByPageIdAndVersion(pageId, 4)).isPresent(); // 현재본 리비전
        events.reset();

        JsonNode first = postJson("/pages/" + pageId + "/revisions:batch", fixture("revisions-batch.request.json"));
        assertThat(first.path("results")).extracting(r -> r.path("outcome").asText())
                .containsExactly("CREATED", "CREATED");
        assertShape(first, fixture("revisions-batch.response.json"));
        JsonNode again = postJson("/pages/" + pageId + "/revisions:batch", fixture("revisions-batch.request.json"));
        assertThat(again.path("results")).extracting(r -> r.path("outcome").asText())
                .containsExactly("EXISTING", "EXISTING");

        assertThat(revisions.findByPageIdAndVersion(pageId, 1).orElseThrow().getContent()).isEqualTo("첫 판");
        // 제목이 없는 판은 현재 제목을 쓴다, 시각은 원본 것
        assertThat(revisions.findByPageIdAndVersion(pageId, 2).orElseThrow().getTitle()).isEqualTo("긴 이력 문서");
        assertThat(jdbc.queryForObject("select created_at from page_revision where page_id = ? and version = 1",
                java.sql.Timestamp.class, pageId).toInstant()).isEqualTo(java.time.Instant.parse("2019-03-04T05:06:07Z"));
        assertThat(jdbc.queryForObject("select version from page where id = ?", Integer.class, pageId)).isEqualTo(4);
        assertThat(events.events).as("이력 청크는 색인 이벤트를 만들지 않는다").isEmpty();
    }

    @Test
    void 예약_범위_밖_position은_400_slots와_revisions_동시_사용과_보관_개수_초과도_400() throws Exception {
        long pageId = createWithSlots(2);
        ObjectNode body = fixture("revisions-batch.request.json");
        ((ObjectNode) body.withArray("revisions").get(1)).put("position", 3);
        mvc.perform(internal(post(BASE + "/pages/{id}/revisions:batch", pageId))
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest());

        ObjectNode both = fixture("create-page.request.json");
        both.put("spaceId", spaceId);
        both.put("historySlots", 2);
        mvc.perform(internal(post(BASE + "/pages")).contentType(MediaType.APPLICATION_JSON).content(both.toString()))
                .andExpect(status().isBadRequest());

        ObjectNode tooMany = fixture("create-page-history-slots.request.json");
        tooMany.put("spaceId", spaceId);
        tooMany.put("historySlots", 5); // 테스트 keep-count = 5 → 현재본 1을 빼고 4까지(Codex 61 P2)
        mvc.perform(internal(post(BASE + "/pages")).contentType(MediaType.APPLICATION_JSON).content(tooMany.toString()))
                .andExpect(status().isBadRequest());
    }

    // ── 댓글 ──

    @Test
    void 댓글은_같은_import_key로_두_번_보내도_하나이고_사람이_지운_댓글은_되살리지_않는다() throws Exception {
        long pageId = createWithSlots(0);
        JsonNode first = postComment(pageId, "c-key");
        JsonNode second = postComment(pageId, "c-key");
        assertThat(first.path("outcome").asText()).isEqualTo("CREATED");
        assertThat(second.path("outcome").asText()).isEqualTo("EXISTING");
        assertThat(second.path("commentId").asLong()).isEqualTo(first.path("commentId").asLong());
        assertThat(comments.countByPageId(pageId)).isEqualTo(1);

        comments.deleteById(first.path("commentId").asLong());
        JsonNode third = postComment(pageId, "c-key");
        assertThat(third.path("outcome").asText()).isEqualTo("DELETED");
        assertThat(comments.countByPageId(pageId)).isZero();
    }

    @Test
    void 같은_키_동시_두_요청도_댓글은_하나로_수렴한다() throws Exception {
        long pageId = createWithSlots(0);
        var req = new com.platform.wikibackend.importapi.dto.WikiImportRequests.CreateComment(
                null, null, "동시", "본문", null);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Long> call = () -> service.createComment(ACTOR, pageId, req, "race-key").commentId();
            List<Future<Long>> results = pool.invokeAll(List.of(call, call));
            assertThat(results.get(0).get()).isEqualTo(results.get(1).get());
        } finally {
            pool.shutdownNow();
        }
        assertThat(comments.countByPageId(pageId)).isEqualTo(1);
    }

    @Test
    void 댓글_배치는_부모를_import_key로_잇고_못_찾은_부모는_그_항목만_PARENT_NOT_FOUND() throws Exception {
        long pageId = createWithSlots(0);
        ObjectNode body = fixture("comments-batch.request.json");
        ObjectNode orphan = ((ArrayNode) body.withArray("comments")).addObject();
        orphan.put("importKey", "c-orphan");
        orphan.put("parentImportKey", "없는-부모");
        orphan.put("body", "고아");

        JsonNode result = postJson("/pages/" + pageId + "/comments:batch", body);

        assertThat(result.path("results")).extracting(r -> r.path("outcome").asText())
                .containsExactly("CREATED", "CREATED", "PARENT_NOT_FOUND");
        long parent = result.path("results").get(0).path("commentId").asLong();
        long child = result.path("results").get(1).path("commentId").asLong();
        assertThat(comments.findById(child).orElseThrow().getParentId()).isEqualTo(parent);
        assertShape(result, fixture("comments-batch.response.json"));

        JsonNode again = postJson("/pages/" + pageId + "/comments:batch", fixture("comments-batch.request.json"));
        assertThat(again.path("results")).extracting(r -> r.path("outcome").asText())
                .containsExactly("EXISTING", "EXISTING");
        assertThat(comments.countByPageId(pageId)).isEqualTo(2);
    }

    @Test
    void 댓글_배치_항목에_import_key가_없으면_400() throws Exception {
        long pageId = createWithSlots(0);
        ObjectNode body = fixture("comments-batch.request.json");
        ((ObjectNode) body.withArray("comments").get(0)).putNull("importKey");
        mvc.perform(internal(post(BASE + "/pages/{id}/comments:batch", pageId))
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest());
        assertThat(comments.countByPageId(pageId)).isZero();
    }

    // ── 존재 확인·키셋·검증 조회 ──

    @Test
    void 배치_존재_확인은_살아_있는_id와_import_key_대응을_돌려준다() throws Exception {
        long pageId = createWithSlots(0);
        ObjectNode body = fixture("pages-exist.request.json");
        body.putArray("ids").add(pageId).add(999_999L);
        body.putArray("importKeys").add("confluence-dc:wiki.example.com:20001").add("없는-키");

        JsonNode result = postJson("/pages:exists", body);

        assertThat(result.path("existing")).extracting(JsonNode::asLong).containsExactly(pageId);
        assertThat(result.path("byImportKey").path("confluence-dc:wiki.example.com:20001").asLong()).isEqualTo(pageId);
        assertThat(result.path("byImportKey").has("없는-키")).isFalse();
        assertShape(result, fixture("pages-exist.response.json"));
    }

    @Test
    void 첨부_키셋은_id순으로_나눠_주고_마지막에_nextAfter가_null이다() throws Exception {
        long pageId = createWithSlots(0);
        for (int i = 0; i < 3; i++) {
            byte[] content = ("file-" + i).getBytes(StandardCharsets.UTF_8);
            mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                            .header("X-Content-Sha256", sha256(content))
                            .header("X-Filename", "f" + i + ".txt")
                            .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                    .andExpect(status().isOk());
        }

        JsonNode first = getJson("/pages/" + pageId + "/attachments?limit=2");
        assertThat(first.path("attachments")).hasSize(2);
        long cursor = first.path("nextAfter").asLong();
        JsonNode second = getJson("/pages/" + pageId + "/attachments?limit=2&after=" + cursor);
        assertThat(second.path("attachments")).hasSize(1);
        assertThat(second.path("nextAfter").isNull()).isTrue();
        assertThat(second.path("attachments").get(0).path("filename").asText()).isEqualTo("f2.txt");
        assertShape(second, fixture("attachment-page.response.json"));

        JsonNode view = getJson("/pages/" + pageId + "?includeAttachments=false");
        assertThat(view.path("attachments")).isEmpty();
        assertThat(view.path("attachmentCount").asLong()).isEqualTo(3);
        assertThat(getJson("/pages/" + pageId).path("attachments")).hasSize(3); // 기본은 호환(true)

        mvc.perform(internal(get(BASE + "/pages/{id}/attachments", pageId).param("limit", "1001")))
                .andExpect(status().isBadRequest());
    }

    // ── 스페이스 ──

    @Test
    void 스페이스_생성은_키_멱등이고_새로_만들면_요청자에게_ADMIN을_준다() throws Exception {
        JsonNode created = postJson("/spaces", fixture("create-space.request.json"));
        assertThat(created.path("outcome").asText()).isEqualTo("CREATED");
        assertThat(created.path("adminGranted").asBoolean()).isTrue();
        assertShape(created, fixture("create-space.response.json"));

        JsonNode existing = postJson("/spaces", fixture("create-space.request.json"));
        assertThat(existing.path("outcome").asText()).isEqualTo("EXISTING");
        assertThat(existing.path("spaceId").asLong()).isEqualTo(created.path("spaceId").asLong());
        assertThat(spaces.findAll()).extracting(Space::getKey).containsExactlyInAnyOrder("EXT", "MIG");
    }

    @Test
    void 스페이스_집계는_문서_첨부_댓글_리비전을_세고_휴지통은_뺀다() throws Exception {
        long pageId = createWithSlots(2);
        postJson("/pages/" + pageId + "/revisions:batch", fixture("revisions-batch.request.json"));
        postComment(pageId, "stat-c");
        byte[] content = "abc".getBytes(StandardCharsets.UTF_8);
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header("X-Content-Sha256", sha256(content)).header("X-Filename", "a.txt")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andExpect(status().isOk());
        long trashed = createWithSlots(0, "trash-key");
        jdbc.update("update page set deleted_at = now() where id = ?", trashed);

        JsonNode stats = getJson("/spaces/" + spaceId + "/stats");

        assertThat(stats.path("pageCount").asLong()).isEqualTo(1);
        assertThat(stats.path("importedPageCount").asLong()).isEqualTo(1);
        assertThat(stats.path("attachmentCount").asLong()).isEqualTo(1);
        assertThat(stats.path("attachmentBytes").asLong()).isEqualTo(3);
        assertThat(stats.path("commentCount").asLong()).isEqualTo(1);
        assertThat(stats.path("revisionCount").asLong()).isEqualTo(3);
        assertThat(stats.path("openUploadSessions").asLong()).isZero();
        assertShape(stats, fixture("space-stats.response.json"));
    }

    // ── 색인 보류·재색인 ──

    @Test
    void 색인_보류_헤더가_있으면_문서_첨부_이벤트가_없고_재색인이_한_번에_다시_발행한다() throws Exception {
        ObjectNode body = fixture("create-page-history-slots.request.json");
        body.put("spaceId", spaceId);
        long pageId = body(mvc.perform(internal(post(BASE + "/pages"))
                        .header(InternalApi.DEFER_INDEXING_HEADER, "true")
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk())).path("pageId").asLong();
        byte[] content = "deferred".getBytes(StandardCharsets.UTF_8);
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header(InternalApi.DEFER_INDEXING_HEADER, "true")
                        .header("X-Content-Sha256", sha256(content)).header("X-Filename", "d.txt")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andExpect(status().isOk());
        assertThat(events.events).as("보류 중에는 색인 이벤트가 없다").isEmpty();

        JsonNode queued = body(mvc.perform(internal(post(BASE + "/spaces/{id}/reindex", spaceId)))
                .andExpect(status().isAccepted()));
        assertShape(queued, fixture("space-reindex.response.json"));

        for (int i = 0; i < 50 && events.events.size() < 2; i++) Thread.sleep(50);
        assertThat(events.events).extracting(EventEnvelope::getPayloadCase).containsExactlyInAnyOrder(
                EventEnvelope.PayloadCase.PAGE_UPDATED, EventEnvelope.PayloadCase.ATTACHMENT_ADDED);

        // 보류 스위치는 요청이 끝나면 꺼진다 — 헤더 없는 다음 요청은 평소처럼 쏜다
        events.reset();
        ObjectNode normal = fixture("create-page-history-slots.request.json");
        normal.put("spaceId", spaceId);
        normal.put("importKey", "normal-key");
        postJson("/pages", normal);
        assertThat(events.events).extracting(EventEnvelope::getPayloadCase)
                .containsExactly(EventEnvelope.PayloadCase.PAGE_CREATED);
    }

    // ── 벌크헤드 ──

    @Test
    void 동시_처리_한도를_넘으면_429와_Retry_After를_주고_자리가_나면_다시_받는다() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<MockHttpServletRequest> held = new java.util.ArrayList<>();
        int capacity = bulkhead.availablePermits();
        assertThat(capacity).isEqualTo(16);
        for (int i = 0; i < capacity; i++) { // 다른 import 요청 16개가 처리 중인 상태를 만든다
            MockHttpServletRequest request = new MockHttpServletRequest();
            bulkhead.preHandle(request, response, null);
            held.add(request);
        }
        try {
            mvc.perform(internal(get(BASE + "/storage-info")))
                    .andExpect(status().isTooManyRequests())
                    .andExpect(header().string("Retry-After", "2"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.error").exists());
        } finally {
            held.forEach(request -> bulkhead.afterCompletion(request, response, null, null));
        }
        mvc.perform(internal(get(BASE + "/storage-info"))).andExpect(status().isOk());
        assertThat(bulkhead.availablePermits()).isEqualTo(capacity);
    }

    @Test
    void 저장소_정보는_좌표_없이_종류와_한도만_준다() throws Exception {
        JsonNode info = getJson("/storage-info");
        assertThat(info.path("writeBackend").asText()).isEqualTo("LOCAL");
        assertThat(info.path("uploadModes")).extracting(JsonNode::asText).containsExactly("proxy");
        assertThat(info.path("importConcurrency").asInt()).isEqualTo(16);
        assertThat(info.path("revisionKeepCount").asInt()).isEqualTo(5);
        assertThat(info.path("usableBytes").asLong()).isPositive();
        assertShape(info, fixture("storage-info.response.json"));
    }

    // ── 원본 삭제 전파(W6) ──

    @Test
    void 이관_문서를_휴지통으로_보내면_하위는_부모_자리로_올라가고_색인_이벤트만_나가며_재요청은_ALREADY_TRASHED() throws Exception {
        long parent = createWithSlots(0, "trash-parent");
        long child = createChild(parent, "trash-child");
        events.reset();
        long notificationsBefore = jdbc.queryForObject("select count(*) from notification", Long.class);

        JsonNode trashed = body(mvc.perform(internal(post(BASE + "/pages/{id}/trash", parent))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedImportKey\":\"trash-parent\"}"))
                .andExpect(status().isOk()));

        assertThat(trashed.path("outcome").asText()).isEqualTo("TRASHED");
        assertThat(trashed.path("trashedIds")).extracting(JsonNode::asLong).containsExactly(parent);
        assertThat(trashed.path("promotedIds")).extracting(JsonNode::asLong).containsExactly(child);
        assertShape(trashed, fixture("trash-page.response.json"));
        assertThat(jdbc.queryForObject("select deleted_at is not null from page where id = ?", Boolean.class, parent)).isTrue();
        assertThat(jdbc.queryForObject("select parent_id from page where id = ?", Long.class, child)).isNull();
        assertThat(events.events).extracting(EventEnvelope::getPayloadCase).containsExactlyInAnyOrder(
                EventEnvelope.PayloadCase.PAGE_DELETED, EventEnvelope.PayloadCase.PAGE_UPDATED);
        assertThat(jdbc.queryForObject("select count(*) from notification", Long.class)).isEqualTo(notificationsBefore);

        JsonNode again = postJson("/pages/" + parent + "/trash", fixture("trash-page.request.json").put("expectedImportKey", "trash-parent"));
        assertThat(again.path("outcome").asText()).isEqualTo("ALREADY_TRASHED");
    }

    @Test
    void 사람이_만든_문서와_키가_다른_요청은_409_cascade에_사람_하위가_있으면_아무것도_지우지_않는다() throws Exception {
        long human = pagesRepo.save(com.platform.wikibackend.domain.Page.of(spaceId, null, "사람 문서", "", ACTOR)).getId();
        mvc.perform(internal(post(BASE + "/pages/{id}/trash", human))).andExpect(status().isConflict());

        long parent = createWithSlots(0, "cascade-parent");
        mvc.perform(internal(post(BASE + "/pages/{id}/trash", parent))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedImportKey\":\"다른-키\"}"))
                .andExpect(status().isConflict());

        long importedChild = createChild(parent, "cascade-child");
        com.platform.wikibackend.domain.Page humanChild =
                com.platform.wikibackend.domain.Page.of(spaceId, importedChild, "사람 하위", "", ACTOR);
        long humanChildId = pagesRepo.save(humanChild).getId();
        mvc.perform(internal(post(BASE + "/pages/{id}/trash", parent))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cascade\":true}"))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select count(*) from page where deleted_at is not null and id in (?, ?, ?)",
                Long.class, parent, importedChild, humanChildId)).isZero();

        jdbc.update("update page set parent_id = null where id = ?", humanChildId);
        JsonNode cascaded = body(mvc.perform(internal(post(BASE + "/pages/{id}/trash", parent))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"cascade\":true}"))
                .andExpect(status().isOk()));
        assertThat(cascaded.path("trashedIds")).extracting(JsonNode::asLong).containsExactly(parent, importedChild);

        mvc.perform(internal(post(BASE + "/pages/{id}/trash", 9_999_999L))).andExpect(status().isNotFound());
    }

    // ── 대조 키셋(W5) ──

    @Test
    void 이관_문서_키셋은_살아_있는_이관_문서만_id순으로_나눠_준다() throws Exception {
        long a = createWithSlots(0, "list-a");
        long b = createWithSlots(0, "list-b");
        long gone = createWithSlots(0, "list-gone");
        jdbc.update("update page set deleted_at = now() where id = ?", gone);
        pagesRepo.save(com.platform.wikibackend.domain.Page.of(spaceId, null, "사람 문서", "", ACTOR));

        JsonNode first = getJson("/spaces/" + spaceId + "/imported-pages?limit=1");
        assertThat(first.path("pages")).extracting(p -> p.path("pageId").asLong()).containsExactly(a);
        JsonNode second = getJson("/spaces/" + spaceId + "/imported-pages?limit=1&after=" + first.path("nextAfter").asLong());
        assertThat(second.path("pages")).extracting(p -> p.path("importKey").asText()).containsExactly("list-b");
        assertThat(second.path("nextAfter").isNull()).isTrue();
        assertShape(second, fixture("imported-pages.response.json"));
        assertThat(b).isGreaterThan(a);
    }

    @Test
    void 이관_첨부_키셋은_원장에_키가_있는_확정_첨부만_준다() throws Exception {
        long pageId = createWithSlots(0);
        byte[] keyed = "keyed".getBytes(StandardCharsets.UTF_8);
        byte[] plain = "plain".getBytes(StandardCharsets.UTF_8);
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header(InternalApi.IMPORT_KEY_HEADER, "att-key-1")
                        .header("X-Content-Sha256", sha256(keyed)).header("X-Filename", "k.txt")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(keyed))
                .andExpect(status().isOk());
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header("X-Content-Sha256", sha256(plain)).header("X-Filename", "p.txt")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(plain))
                .andExpect(status().isOk());

        JsonNode listed = getJson("/spaces/" + spaceId + "/imported-attachments");

        assertThat(listed.path("attachments")).hasSize(1);
        JsonNode item = listed.path("attachments").get(0);
        assertThat(item.path("importKey").asText()).isEqualTo("att-key-1");
        assertThat(item.path("sha256").asText()).isEqualTo(sha256(keyed));
        assertThat(item.path("pageId").asLong()).isEqualTo(pageId);
        assertShape(listed, fixture("imported-attachments.response.json"));
    }

    private long createChild(long parentId, String importKey) throws Exception {
        ObjectNode body = fixture("create-page-history-slots.request.json");
        body.put("spaceId", spaceId);
        body.put("parentId", parentId);
        body.put("historySlots", 0);
        body.put("importKey", importKey);
        return postJson("/pages", body).path("pageId").asLong();
    }

    // ── 멱등 키 형식(E-2.0: 출력 가능한 ASCII 0x21~0x7E, ≤200자) ──

    @Test
    void 쓰기_경로의_import_key는_비ASCII_공백_200자_초과면_400이고_아무것도_만들지_않는다() throws Exception {
        ObjectNode korean = fixture("create-page-history-slots.request.json");
        korean.put("spaceId", spaceId);
        korean.put("importKey", "confluence-dc:wiki:att:설계도.png");
        JsonNode error = body(mvc.perform(internal(post(BASE + "/pages"))
                        .contentType(MediaType.APPLICATION_JSON).content(korean.toString()))
                .andExpect(status().isBadRequest()));
        assertThat(error.path("error").asText()).contains("ASCII");

        ObjectNode tooLong = fixture("create-page-history-slots.request.json");
        tooLong.put("spaceId", spaceId);
        tooLong.put("importKey", "k".repeat(201));
        mvc.perform(internal(post(BASE + "/pages")).contentType(MediaType.APPLICATION_JSON).content(tooLong.toString()))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("select count(*) from page where space_id = ?", Long.class, spaceId)).isZero();

        long pageId = createWithSlots(0, "k".repeat(200)); // 경계값 200자는 받는다
        byte[] content = "x".getBytes(StandardCharsets.UTF_8);
        JsonNode rawError = body(mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header(InternalApi.IMPORT_KEY_HEADER, "att key")
                        .header("X-Content-Sha256", sha256(content)).header("X-Filename", "x.txt")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andExpect(status().isBadRequest()));
        assertShape(rawError, fixture("import-key-invalid.response.json"));
        mvc.perform(internal(post(BASE + "/pages/{id}/comments", pageId))
                        .header(InternalApi.IMPORT_KEY_HEADER, "댓글-키")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture("create-comment.request.json").toString()))
                .andExpect(status().isBadRequest());
        ObjectNode batch = fixture("comments-batch.request.json");
        ((ObjectNode) batch.withArray("comments").get(1)).put("importKey", "답글	키");
        mvc.perform(internal(post(BASE + "/pages/{id}/comments:batch", pageId))
                        .contentType(MediaType.APPLICATION_JSON).content(batch.toString()))
                .andExpect(status().isBadRequest());
        ObjectNode upload = fixture("upload-begin.request.json");
        upload.put("pageId", pageId);
        upload.put("sha256", "a".repeat(64));
        mvc.perform(internal(post(BASE + "/uploads")).header(InternalApi.IMPORT_KEY_HEADER, "é")
                        .contentType(MediaType.APPLICATION_JSON).content(upload.toString()))
                .andExpect(status().isBadRequest());

        assertThat(attachments.findAll()).isEmpty();
        assertThat(comments.countByPageId(pageId)).isZero(); // 배치는 검증이 끝나기 전에 아무것도 쓰지 않는다
        assertThat(jdbc.queryForObject("select count(*) from import_upload_session", Long.class)).isZero();
    }

    @Test
    void 조회_경로는_형식을_검증하지_않는다() throws Exception {
        ObjectNode body = fixture("pages-exist.request.json");
        body.putArray("ids");
        body.putArray("importKeys").add("규칙 이전의 키");
        JsonNode result = postJson("/pages:exists", body);
        assertThat(result.path("byImportKey").size()).isZero();
    }

    // ── 델타 문서 이동(E-2.11, Codex 72 #9) ──

    @Test
    void 이관_이동은_부모와_자리를_바꾸고_형제를_다시_매기며_같은_자리_재전송은_UNCHANGED() throws Exception {
        long a = createWithSlots(0, "mv-a");
        long b = createWithSlots(0, "mv-b");
        long c = createWithSlots(0, "mv-c");
        long d = createChild(a, "mv-d");
        events.reset();

        ObjectNode body = fixture("move-page.request.json");
        body.put("parentId", a);
        body.put("position", 0);
        JsonNode moved = postJson("/pages/" + c + "/move", body);

        assertThat(moved.path("outcome").asText()).isEqualTo("MOVED");
        assertThat(moved.path("parentId").asLong()).isEqualTo(a);
        assertThat(moved.path("position").asInt()).isZero();
        assertShape(moved, fixture("move-page.response.json"));
        assertThat(childrenOrder(a)).containsExactly(c, d);
        assertThat(rootOrder()).containsExactly(a, b);
        assertThat(jdbc.queryForList("select sort_order from page where parent_id is null and space_id = ? order by sort_order",
                Long.class, spaceId)).containsExactly(1L, 2L); // 떠난 그룹도 1..n으로 조밀화
        assertThat(events.events).extracting(EventEnvelope::getPayloadCase)
                .containsExactly(EventEnvelope.PayloadCase.PAGE_UPDATED);

        events.reset();
        JsonNode again = postJson("/pages/" + c + "/move", body);
        assertThat(again.path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(events.events).isEmpty();

        // 같은 부모 안 재정렬: 루트의 B를 맨 앞으로 — 부모가 그대로라 색인 이벤트는 없다
        ObjectNode reorder = fixture("move-page.request.json");
        reorder.putNull("parentId");
        reorder.put("position", 0);
        assertThat(postJson("/pages/" + b + "/move", reorder).path("outcome").asText()).isEqualTo("MOVED");
        assertThat(rootOrder()).containsExactly(b, a);
        assertThat(events.events).isEmpty();

        // position null + 같은 부모 = 제자리(UNCHANGED), 다른 부모로 + null = 맨 뒤
        reorder.putNull("position");
        assertThat(postJson("/pages/" + b + "/move", reorder).path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(postJson("/pages/" + d + "/move", reorder).path("position").asInt()).isEqualTo(2);
        assertThat(rootOrder()).containsExactly(b, a, d);
    }

    @Test
    void 이관_이동의_순환_다른_스페이스는_400_없는_부모는_404_버전_불일치는_409() throws Exception {
        long a = createWithSlots(0, "mv2-a");
        long d = createChild(a, "mv2-d");
        ObjectNode cycle = fixture("move-page.request.json");
        cycle.put("parentId", d);
        mvc.perform(internal(post(BASE + "/pages/{id}/move", a)).contentType(MediaType.APPLICATION_JSON)
                        .content(cycle.toString()))
                .andExpect(status().isBadRequest());

        long otherSpace = spaces.save(Space.of("OTH", "다른 곳", null, ACTOR)).getId();
        long foreign = pagesRepo.save(com.platform.wikibackend.domain.Page.of(otherSpace, null, "남의 문서", "", ACTOR)).getId();
        ObjectNode cross = fixture("move-page.request.json");
        cross.put("parentId", foreign);
        JsonNode crossError = body(mvc.perform(internal(post(BASE + "/pages/{id}/move", a))
                        .contentType(MediaType.APPLICATION_JSON).content(cross.toString()))
                .andExpect(status().isBadRequest()));
        assertThat(crossError.path("error").asText()).contains("같은 스페이스");

        ObjectNode missing = fixture("move-page.request.json");
        missing.put("parentId", 9_999_999L);
        mvc.perform(internal(post(BASE + "/pages/{id}/move", a)).contentType(MediaType.APPLICATION_JSON)
                        .content(missing.toString()))
                .andExpect(status().isNotFound());
        mvc.perform(internal(post(BASE + "/pages/{id}/move", 9_999_999L)).contentType(MediaType.APPLICATION_JSON)
                        .content(fixture("move-page.request.json").put("parentId", a).toString()))
                .andExpect(status().isNotFound());

        int version = jdbc.queryForObject("select version from page where id = ?", Integer.class, d);
        ObjectNode stale = fixture("move-page.request.json");
        stale.putNull("parentId");
        stale.put("expectedVersion", version + 1);
        mvc.perform(internal(post(BASE + "/pages/{id}/move", d)).contentType(MediaType.APPLICATION_JSON)
                        .content(stale.toString()))
                .andExpect(status().isConflict());
        assertThat(jdbc.queryForObject("select parent_id from page where id = ?", Long.class, d)).isEqualTo(a);

        stale.put("expectedVersion", version);
        assertThat(postJson("/pages/" + d + "/move", stale).path("parentId").isNull()).isTrue();
    }

    /** 루트에 섞인 블로그 글은 트리 자리 계산에 들어가지 않는다(Codex 75 P1): [블로그, A, B]에서 B는 자리 1이다. */
    @Test
    void 루트의_블로그_글은_자리_계산에서_빠진다() throws Exception {
        ObjectNode blog = fixture("create-page-history-slots.request.json");
        blog.put("spaceId", spaceId);
        blog.put("importKey", "mv-blog");
        blog.put("type", "blog");
        blog.put("historySlots", 0);
        long blogId = postJson("/pages", blog).path("pageId").asLong();
        long a = createWithSlots(0, "mv3-a");
        long b = createWithSlots(0, "mv3-b");
        assertThat(jdbc.queryForList("select id from page where parent_id is null and space_id = ? order by sort_order",
                Long.class, spaceId)).containsExactly(blogId, a, b);

        ObjectNode stay = fixture("move-page.request.json");
        stay.putNull("parentId");
        stay.put("position", 1);
        JsonNode same = postJson("/pages/" + b + "/move", stay);
        assertThat(same.path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(same.path("position").asInt()).isEqualTo(1);

        stay.put("position", 0);
        JsonNode front = postJson("/pages/" + b + "/move", stay);
        assertThat(front.path("outcome").asText()).isEqualTo("MOVED");
        assertThat(front.path("position").asInt()).isZero();
        assertThat(jdbc.queryForList("select id from page where parent_id is null and space_id = ? and type <> 'BLOG'"
                + " order by sort_order", Long.class, spaceId)).containsExactly(b, a);
    }

    /**
     * 읽기와 잠금 사이에 커밋된 편집을 잠근 뒤 다시 읽어 본다(Codex 75 P1) — 같은 트랜잭션이 문서를 먼저 읽어 영속 컨텍스트에
     * 올려 둔 상태에서 다른 연결이 버전을 올리면, 낡은 expectedVersion은 409여야 한다.
     */
    @Test
    void 읽은_뒤_잠그기_전에_커밋된_편집은_409() throws Exception {
        long page = createWithSlots(0, "mv4-a");
        int version = jdbc.queryForObject("select version from page where id = ?", Integer.class, page);
        org.springframework.transaction.support.TransactionTemplate tx =
                new org.springframework.transaction.support.TransactionTemplate(transactions);

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            pagesRepo.findById(page).orElseThrow(); // 먼저 읽어 둔다(이동 경로의 getOwned와 같은 상태)
            Thread editor = new Thread(() -> jdbc.update("update page set version = version + 1 where id = ?", page));
            editor.start();
            try {
                editor.join();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            moves.moveImported(ACTOR, page, null, 0, (long) version);
        })).isInstanceOf(com.platform.common.error.ConflictException.class);
    }

    private List<Long> childrenOrder(long parentId) {
        return jdbc.queryForList("select id from page where parent_id = ? and deleted_at is null order by sort_order",
                Long.class, parentId);
    }

    private List<Long> rootOrder() {
        return jdbc.queryForList("select id from page where parent_id is null and space_id = ? and deleted_at is null"
                + " order by sort_order", Long.class, spaceId);
    }

    // ── 링크 정리 재개 멱등·expectedVersion(BE1 64 #3) ──

    @Test
    void 같은_본문_재전송은_버전이_올라_있어도_no_op이고_다른_본문은_expectedVersion이_다르면_409() throws Exception {
        long pageId = createWithSlots(0, "fixup-key");
        int v1 = jdbc.queryForObject("select version from page where id = ?", Integer.class, pageId);
        ObjectNode fixup = fixture("rewrite-content.request.json");
        fixup.put("content", "링크 정리된 본문");
        fixup.put("bumpVersion", true);
        fixup.put("changeNote", "이관 링크 정리");
        fixup.put("expectedVersion", v1);

        JsonNode first = putJson("/pages/" + pageId + "/content", fixup);
        assertThat(first.path("changed").asBoolean()).isTrue();
        assertThat(first.path("version").asInt()).isEqualTo(v1 + 1);
        long revisionsAfter = revisions.countByPageId(pageId);

        // 엔진이 기록 전에 죽어 같은 요청을 다시 보냈다 — 버전은 이미 올라 있지만 같은 본문이면 아무것도 하지 않는다
        JsonNode resend = putJson("/pages/" + pageId + "/content", fixup);
        assertThat(resend.path("changed").asBoolean()).isFalse();
        assertThat(resend.path("version").asInt()).isEqualTo(v1 + 1);
        assertThat(revisions.countByPageId(pageId)).isEqualTo(revisionsAfter);

        // 그 사이 사람이 고쳤다면(버전이 다르고 본문도 다르면) 덮지 않는다
        ObjectNode stale = fixup.deepCopy();
        stale.put("content", "엔진이 만든 다른 본문");
        stale.put("expectedVersion", v1);
        JsonNode error = body(mvc.perform(internal(put(BASE + "/pages/{id}/content", pageId))
                        .contentType(MediaType.APPLICATION_JSON).content(stale.toString()))
                .andExpect(status().isConflict()));
        assertThat(error.path("error").asText()).contains("먼저 수정");
        assertThat(jdbc.queryForObject("select content from page where id = ?", String.class, pageId))
                .isEqualTo("링크 정리된 본문");

        // expectedVersion을 비우면 예전처럼 검사 없이 쓴다(구버전 엔진 호환)
        stale.putNull("expectedVersion");
        assertThat(putJson("/pages/" + pageId + "/content", stale).path("changed").asBoolean()).isTrue();
    }

    private JsonNode putJson(String path, JsonNode body) throws Exception {
        return body(mvc.perform(internal(put(BASE + path))
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()));
    }

    // ── Codex 61 후속 ──

    @Test
    void 이력_자리는_보관_개수_빼기_1까지_받는다() throws Exception {
        assertThat(createWithSlots(4, "slots-4")).isPositive(); // keep-count 5 - 현재본 1
    }

    @Test
    void 이력_청크의_데이터_오류는_EXISTING으로_삼키지_않고_400() throws Exception {
        long pageId = createWithSlots(2, "slot-bad-note");
        ObjectNode body = fixture("revisions-batch.request.json");
        ((ObjectNode) body.withArray("revisions").get(0)).put("changeNote", "n".repeat(501));
        mvc.perform(internal(post(BASE + "/pages/{id}/revisions:batch", pageId))
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isBadRequest());
        assertThat(revisions.findByPageIdAndVersion(pageId, 1)).isEmpty();
    }

    @Test
    void 같은_내용_사전_확인으로_끝나도_키_원장을_남기고_키가_여럿인_첨부도_대조_키셋이_빠짐없이_넘긴다() throws Exception {
        long pageId = createWithSlots(0);
        byte[] content = "same".getBytes(StandardCharsets.UTF_8);
        raw(pageId, content, "s.txt", "origin-k1").andExpect(status().isOk());
        JsonNode unchanged = body(raw(pageId, content, "s.txt", "origin-k2").andExpect(status().isOk()));
        assertThat(unchanged.path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(jdbc.queryForObject("select count(*) from import_origin where kind = 'ATTACHMENT'", Long.class))
                .isEqualTo(2);

        JsonNode first = getJson("/spaces/" + spaceId + "/imported-attachments?limit=1");
        assertThat(first.path("attachments")).hasSize(1);
        JsonNode second = getJson("/spaces/" + spaceId + "/imported-attachments?limit=1&after="
                + first.path("nextAfter").asLong() + "&afterOrigin=" + first.path("nextAfterOrigin").asLong());
        assertThat(second.path("attachments")).hasSize(1);
        assertThat(second.path("nextAfter").isNull()).isTrue();
        assertThat(List.of(first.path("attachments").get(0).path("importKey").asText(),
                second.path("attachments").get(0).path("importKey").asText()))
                .containsExactly("origin-k1", "origin-k2");
    }

    @Test
    void 이관_스페이스의_key_30자_name_100자를_넘으면_400() throws Exception {
        ObjectNode longKey = fixture("create-space.request.json");
        longKey.put("key", "K".repeat(31));
        mvc.perform(internal(post(BASE + "/spaces")).contentType(MediaType.APPLICATION_JSON).content(longKey.toString()))
                .andExpect(status().isBadRequest());
        ObjectNode longName = fixture("create-space.request.json");
        longName.put("name", "이".repeat(101));
        mvc.perform(internal(post(BASE + "/spaces")).contentType(MediaType.APPLICATION_JSON).content(longName.toString()))
                .andExpect(status().isBadRequest());
        assertThat(spaces.findAll()).extracting(Space::getKey).containsExactly("EXT");
    }

    private ResultActions raw(long pageId, byte[] content, String filename, String key) throws Exception {
        return mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                .header(InternalApi.IMPORT_KEY_HEADER, key)
                .header("X-Content-Sha256", sha256(content)).header("X-Filename", filename)
                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content));
    }

    // ── 도우미 ──

    private long createWithSlots(int slots) throws Exception {
        return createWithSlots(slots, "confluence-dc:wiki.example.com:20001");
    }

    private long createWithSlots(int slots, String importKey) throws Exception {
        ObjectNode body = fixture("create-page-history-slots.request.json");
        body.put("spaceId", spaceId);
        body.put("historySlots", slots);
        body.put("importKey", importKey);
        return postJson("/pages", body).path("pageId").asLong();
    }

    private JsonNode postComment(long pageId, String key) throws Exception {
        return body(mvc.perform(internal(post(BASE + "/pages/{id}/comments", pageId))
                        .header(InternalApi.IMPORT_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture("create-comment.request.json").toString()))
                .andExpect(status().isOk()));
    }

    private JsonNode postJson(String path, JsonNode body) throws Exception {
        return body(mvc.perform(internal(post(BASE + path))
                        .contentType(MediaType.APPLICATION_JSON).content(body.toString()))
                .andExpect(status().isOk()));
    }

    private JsonNode getJson(String path) throws Exception {
        return body(mvc.perform(internal(get(BASE + path))).andExpect(status().isOk()));
    }

    private static MockHttpServletRequestBuilder internal(MockHttpServletRequestBuilder request) {
        return request.header(InternalApi.TOKEN_HEADER, TOKEN).header(InternalApi.ACTOR_HEADER, ACTOR);
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray());
    }

    private ObjectNode fixture(String name) {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/import-api/" + name)) {
            assertThat(in).as("픽스처 없음: " + name).isNotNull();
            return (ObjectNode) json.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void assertShape(JsonNode actual, JsonNode expected) {
        ImportUploadApiTest.assertShape(actual, expected);
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
