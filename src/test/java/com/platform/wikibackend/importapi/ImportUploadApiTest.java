package com.platform.wikibackend.importapi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.wikibackend.TestPages;
import com.platform.wikibackend.config.InternalApi;
import com.platform.wikibackend.domain.Attachment;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.importapi.upload.ImportUploadService;
import com.platform.wikibackend.repository.AttachmentRepository;
import com.platform.wikibackend.repository.AttachmentVersionRepository;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import com.platform.wikibackend.support.SyntheticBytes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 이관 첨부 바이트 경로(WIKI-2 W2, 계약 E-2.2·E-2.3) — raw 단일 요청과 업로드 세션(proxy, 로컬 저장소).
 *
 * 지키는 것: (1) 위키가 받은 바이트의 지문·길이를 직접 검증하고 다르면 저장하지 않는다(422),
 * (2) 같은 원본은 두 번 들어오지 않는다(import key·내용 지문), (3) 끊긴 업로드는 받은 파트 다음부터 이어진다,
 * (4) 큰 파일도 스트림으로만 지난다(배열 없이 수백 MB).
 */
@SpringBootTest
@ActiveProfiles("test")
// 속성은 WikiImportApiTest와 똑같이 둔다 — 다르면 Spring 테스트 컨텍스트가 하나 더 생기고, 캐시에서 밀려난
// 컨텍스트의 create-drop이 공유 H2(wikidb)의 스키마를 지워 다른 스위트가 깨진다.
@TestPropertySource(properties = "platform.wiki.internal-token=test-internal-token")
class ImportUploadApiTest {

    private static final String BASE = "/internal/wiki/import";
    private static final String TOKEN = "test-internal-token";
    private static final long ACTOR = 42L;
    private static final int MIB = 1024 * 1024;
    private static final long PART = 5L * MIB;

    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired SpaceRepository spaces;
    @Autowired PageRepository pages;
    @Autowired AttachmentRepository attachments;
    @Autowired AttachmentVersionRepository attachmentVersions;
    @Autowired ImportUploadService uploads;
    @Autowired com.platform.wikibackend.event.RecordingEventPublisher events;
    @Value("${platform.wiki.files-dir}") String filesDir;

    MockMvc mvc;
    long pageId;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        jdbc.update("delete from import_upload_part");
        jdbc.update("delete from import_upload_session");
        jdbc.update("delete from import_origin");
        attachmentVersions.deleteAll();
        attachments.deleteAll();
        TestPages.deleteAll(jdbc);
        spaces.deleteAll();
        long spaceId = spaces.save(Space.of("MIG", "이관", null, ACTOR)).getId();
        pageId = pages.save(Page.of(spaceId, null, "첨부 문서", "", ACTOR)).getId();
    }

    // ── 업로드 세션 ──

    @Test
    void 파트를_순서대로_보내면_complete가_즉시_끝나고_첨부가_원본과_같다() throws Exception {
        long size = 2 * PART + 4321;
        byte[] content = png(size);
        JsonNode session = begin(content, "key-1", 201);
        String id = session.path("uploadId").asText();
        assertThat(session.path("partCount").asInt()).isEqualTo(3);
        assertThat(session.path("partSizeBytes").asLong()).isEqualTo(PART);
        assertThat(session.path("status").asText()).isEqualTo("OPEN");
        assertThat(session.path("mode").asText()).isEqualTo("proxy"); // LOCAL 저장소는 늘 proxy
        assertThat(session.path("targets")).hasSize(3);
        assertThat(session.path("targets").get(0).path("url").asText())
                .isEqualTo(BASE + "/uploads/" + id + "/parts/1");
        assertThat(session.path("targets").get(0).path("method").asText()).isEqualTo("PUT");

        for (int n = 1; n <= 3; n++) {
            JsonNode part = body(putPart(id, n, slice(content, n)).andExpect(status().isOk()));
            assertThat(part.path("partNumber").asInt()).isEqualTo(n);
        }
        JsonNode done = body(mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isOk()));

        assertThat(done.path("status").asText()).isEqualTo("COMPLETED");
        JsonNode attachment = done.path("attachment");
        assertThat(attachment.path("outcome").asText()).isEqualTo("CREATED");
        assertThat(attachment.path("sizeBytes").asLong()).isEqualTo(size);
        assertThat(attachment.path("sha256").asText()).isEqualTo(sha256(content));
        Attachment row = attachments.findById(attachment.path("attachmentId").asLong()).orElseThrow();
        assertThat(row.getContentType()).isEqualTo("image/png"); // 첫 파트 바이트로 판정
        assertThat(row.getFilename()).isEqualTo("대형 그림.png");
        Path stored = Path.of(filesDir).resolve(row.getStorageKey());
        assertThat(sha256(Files.readAllBytes(stored))).isEqualTo(sha256(content));
        // 끝난 세션의 파트 행은 치운다, 다시 complete해도 같은 결과(멱등)
        assertThat(jdbc.queryForObject("select count(*) from import_upload_part where session_id = ?",
                Long.class, id)).isZero();
        JsonNode again = body(mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isOk()));
        assertThat(again.path("attachment").path("attachmentId").asLong()).isEqualTo(row.getId());
    }

    @Test
    void 같은_import_key로_다시_열면_같은_세션이_받은_파트_다음부터_이어진다() throws Exception {
        byte[] content = png(2 * PART + 10);
        String id = begin(content, "key-resume", 201).path("uploadId").asText();
        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());

        JsonNode resumed = begin(content, "key-resume", 200);

        assertThat(resumed.path("uploadId").asText()).isEqualTo(id);
        assertThat(resumed.path("receivedParts")).extracting(JsonNode::asInt).containsExactly(1);
        assertThat(resumed.path("receivedBytes").asLong()).isEqualTo(PART);
        assertThat(resumed.path("targets")).extracting(t -> t.path("partNumber").asInt()).containsExactly(2, 3);
        JsonNode targets = body(mvc.perform(internal(get(BASE + "/uploads/{id}/parts", id).param("numbers", "3,1")))
                .andExpect(status().isOk()));
        assertThat(targets.path("targets")).extracting(t -> t.path("partNumber").asInt()).containsExactly(1, 3);
        assertShape(targets, fixture("upload-parts.response.json"));
    }

    @Test
    void 원본이_바뀐_같은_키는_옛_세션을_버리고_새로_연다() throws Exception {
        byte[] first = png(PART + 1);
        String old = begin(first, "key-changed", 201).path("uploadId").asText();

        byte[] second = png(PART + 2);
        String fresh = begin(second, "key-changed", 201).path("uploadId").asText();

        assertThat(fresh).isNotEqualTo(old);
        assertThat(uploads.view(old).status()).isEqualTo("ABORTED");
    }

    @Test
    void 순서가_뒤섞인_작은_파일은_complete가_저장_객체를_다시_읽어_즉시_검증한다() throws Exception {
        byte[] content = png(2 * PART + 99);
        String id = begin(content, null, 201).path("uploadId").asText();
        for (int n : new int[]{2, 3, 1}) {
            putPart(id, n, slice(content, n)).andExpect(status().isOk());
        }

        JsonNode done = body(mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isOk())); // 64MiB 이하는 요청 안에서 재읽기 검증

        assertThat(done.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.path("attachment").path("sha256").asText()).isEqualTo(sha256(content));
    }

    /** 64MiB를 넘고 순서가 뒤섞이면 202 VERIFYING → 비동기 재읽기 검증 → 폴링하면 COMPLETED. */
    @Test
    void 큰_파일이_순서_없이_오면_202_VERIFYING이고_비동기_검증_뒤_COMPLETED가_된다() throws Exception {
        long part = 16L * MIB;
        long size = 5 * part; // 80MiB
        long seed = 77;
        String id = uploads.begin(ACTOR, null, new com.platform.wikibackend.importapi.dto.WikiImportRequests.BeginUpload(
                pageId, "unordered.bin", null, size, SyntheticBytes.sha256(seed, 0, size), part, null)).view().uploadId();
        for (int n : new int[]{3, 1, 5, 2, 4}) {
            long offset = (n - 1) * part;
            uploads.uploadPart(id, n, part, SyntheticBytes.sha256(seed, offset, part),
                    SyntheticBytes.slice(seed, offset, part));
        }

        var accepted = uploads.complete(id, null);

        assertThat(accepted.async()).isTrue();
        JsonNode done = awaitTerminal(id);
        assertThat(done.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(done.path("attachment").path("sha256").asText()).isEqualTo(SyntheticBytes.sha256(seed, 0, size));
    }

    @Test
    void 전체_sha256이_선언과_다르면_422이고_세션은_FAILED_저장_객체는_남지_않는다() throws Exception {
        byte[] content = png(PART + 7);
        ObjectNode req = beginBody(content);
        req.put("sha256", "f".repeat(64));
        String id = body(mvc.perform(internal(post(BASE + "/uploads"))
                        .contentType(MediaType.APPLICATION_JSON).content(req.toString()))
                .andExpect(status().isCreated())).path("uploadId").asText();
        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());
        putPart(id, 2, slice(content, 2)).andExpect(status().isOk());

        mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isUnprocessableContent());

        assertThat(uploads.view(id).status()).isEqualTo("FAILED");
        assertThat(attachments.findAll()).isEmpty();
        String key = jdbc.queryForObject("select storage_key from import_upload_session where id = ?", String.class, id);
        assertThat(Files.exists(Path.of(filesDir).resolve(key))).isFalse();
    }

    @Test
    void 파트_지문이_다르면_422이고_기록되지_않아_같은_번호로_다시_보내면_된다() throws Exception {
        byte[] content = png(PART + 5);
        String id = begin(content, null, 201).path("uploadId").asText();

        mvc.perform(internal(put(BASE + "/uploads/{id}/parts/{n}", id, 1))
                        .header("X-Part-Sha256", "0".repeat(64))
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content(slice(content, 1)))
                .andExpect(status().isUnprocessableContent());
        assertThat(uploads.view(id).receivedParts()).isEmpty();

        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());
        assertThat(uploads.view(id).receivedParts()).containsExactly(1);
    }

    @Test
    void 파트_길이_번호가_틀리면_400_빠진_파트로_완료하면_409() throws Exception {
        byte[] content = png(PART + 5);
        String id = begin(content, null, 201).path("uploadId").asText();

        byte[] shortPart = new byte[100];
        mvc.perform(internal(put(BASE + "/uploads/{id}/parts/{n}", id, 1))
                        .header("X-Part-Sha256", sha256(shortPart))
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(shortPart))
                .andExpect(status().isBadRequest());
        mvc.perform(internal(put(BASE + "/uploads/{id}/parts/{n}", id, 9))
                        .header("X-Part-Sha256", sha256(shortPart))
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(shortPart))
                .andExpect(status().isBadRequest());
        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());

        mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isConflict());
    }

    @Test
    void 중단하면_204이고_그_뒤_파트는_409_완료된_세션은_중단할_수_없다() throws Exception {
        byte[] content = png(PART + 5);
        String id = begin(content, null, 201).path("uploadId").asText();

        mvc.perform(internal(delete(BASE + "/uploads/{id}", id))).andExpect(status().isNoContent());
        mvc.perform(internal(delete(BASE + "/uploads/{id}", id))).andExpect(status().isNoContent());
        putPart(id, 1, slice(content, 1)).andExpect(status().isConflict());

        byte[] other = png(PART + 6);
        String done = begin(other, null, 201).path("uploadId").asText();
        putPart(done, 1, slice(other, 1)).andExpect(status().isOk());
        putPart(done, 2, slice(other, 2)).andExpect(status().isOk());
        mvc.perform(internal(post(BASE + "/uploads/{id}/complete", done))).andExpect(status().isOk());
        mvc.perform(internal(delete(BASE + "/uploads/{id}", done))).andExpect(status().isConflict());
    }

    @Test
    void 같은_내용이_이미_있으면_세션_없이_UNCHANGED로_끝난다() throws Exception {
        byte[] content = png(PART + 3);
        String id = begin(content, "key-same", 201).path("uploadId").asText();
        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());
        putPart(id, 2, slice(content, 2)).andExpect(status().isOk());
        long attachmentId = body(mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isOk())).path("attachment").path("attachmentId").asLong();

        JsonNode again = begin(content, "key-same", 200);

        assertThat(again.path("uploadId").isNull()).isTrue();
        assertThat(again.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(again.path("attachment").path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(again.path("attachment").path("attachmentId").asLong()).isEqualTo(attachmentId);
    }

    @Test
    void 이관_상한을_넘는_크기는_413() throws Exception {
        ObjectNode req = beginBody(png(10));
        req.put("sizeBytes", 60L * 1024 * MIB); // 60GiB > 기본 50GiB
        mvc.perform(internal(post(BASE + "/uploads"))
                        .contentType(MediaType.APPLICATION_JSON).content(req.toString()))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void 만료된_열린_세션은_정리_작업이_중단하고_스테이징을_지운다() throws Exception {
        byte[] content = png(PART + 5);
        String id = begin(content, null, 201).path("uploadId").asText();
        putPart(id, 1, slice(content, 1)).andExpect(status().isOk());
        jdbc.update("update import_upload_session set expires_at = ? where id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(60)), id);

        assertThat(uploads.abortExpired(10)).isEqualTo(1);

        assertThat(uploads.view(id).status()).isEqualTo("ABORTED");
        String uploadId = jdbc.queryForObject("select storage_upload_id from import_upload_session where id = ?",
                String.class, id);
        assertThat(Files.exists(Path.of(filesDir).resolve(".uploads").resolve(uploadId + ".part"))).isFalse();
    }

    /**
     * 큰 파일은 배열 없이 스트림으로만 지난다 — 96MiB(16MiB × 6)를 시드 스트림으로 생성해 서비스에 바로 흘린다
     * (MockMvc는 본문을 byte[]로만 받으므로 여기서는 쓰지 않는다).
     */
    @Test
    void 수십_MB_파일도_스트림으로_받아_지문이_원본과_같다() {
        long part = 16L * MIB;
        long size = 6 * part;
        long seed = 99;
        var begun = uploads.begin(ACTOR, null, new com.platform.wikibackend.importapi.dto.WikiImportRequests.BeginUpload(
                pageId, "large.bin", null, size, SyntheticBytes.sha256(seed, 0, size), part, null));
        String id = begun.view().uploadId();
        for (int n = 1; n <= 6; n++) {
            long offset = (n - 1) * part;
            uploads.uploadPart(id, n, part, SyntheticBytes.sha256(seed, offset, part),
                    SyntheticBytes.slice(seed, offset, part));
        }

        var done = uploads.complete(id, null);

        assertThat(done.async()).isFalse();
        assertThat(done.view().attachment().sizeBytes()).isEqualTo(size);
        assertThat(done.view().attachment().sha256()).isEqualTo(SyntheticBytes.sha256(seed, 0, size));
    }

    @Test
    void 세션_응답은_픽스처와_같은_모양이다() throws Exception {
        byte[] content = png(2 * PART + 1);
        JsonNode session = begin(content, null, 201);
        assertShape(session, fixture("upload-session.response.json"));
        JsonNode part = body(putPart(session.path("uploadId").asText(), 1, slice(content, 1))
                .andExpect(status().isOk()));
        assertShape(part, fixture("upload-part.response.json"));
        // complete 본문(선택)도 픽스처 그대로 받는다 — 파트 지문이 다르면 422
        mvc.perform(internal(post(BASE + "/uploads/{id}/complete", session.path("uploadId").asText()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(fixture("upload-complete.request.json").toString()))
                .andExpect(status().isConflict()); // 파트 2·3이 아직 없다
    }

    // ── raw ──

    @Test
    void raw는_처음이면_CREATED_같은_키_같은_내용이면_UNCHANGED_다른_내용이면_NEW_VERSION() throws Exception {
        byte[] first = png(2000);
        JsonNode created = body(raw(first, "그림.png", "raw-1").andExpect(status().isOk()));
        assertThat(created.path("outcome").asText()).isEqualTo("CREATED");
        assertThat(created.path("sizeBytes").asLong()).isEqualTo(2000);
        assertThat(created.path("sha256").asText()).isEqualTo(sha256(first));
        assertShape(created, fixture("attachment.response.json"));

        JsonNode unchanged = body(raw(first, "다른 이름.png", "raw-1").andExpect(status().isOk()));
        assertThat(unchanged.path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(unchanged.path("attachmentId").asLong()).isEqualTo(created.path("attachmentId").asLong());

        byte[] second = png(2100);
        JsonNode replaced = body(raw(second, "다른 이름.png", "raw-1").andExpect(status().isOk()));
        assertThat(replaced.path("outcome").asText()).isEqualTo("NEW_VERSION");
        assertThat(replaced.path("attachmentId").asLong()).isEqualTo(created.path("attachmentId").asLong());
        assertThat(attachments.findAll()).hasSize(1);
    }

    @Test
    void raw_지문이_다르면_422이고_첨부도_저장_객체도_남지_않는다() throws Exception {
        byte[] content = png(500);
        long before = countStoredFiles();
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header("X-Content-Sha256", "a".repeat(64))
                        .header("X-Filename", "x.png")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andExpect(status().isUnprocessableContent());
        assertThat(attachments.findAll()).isEmpty();
        assertThat(countStoredFiles()).isEqualTo(before);
    }

    @Test
    void raw_상한을_넘으면_413_지문이_없으면_400() throws Exception {
        byte[] big = png(16L * MIB + 1); // 기본 raw 상한 16MiB
        raw(big, "big.png", null).andExpect(status().isPayloadTooLarge());
        mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header("X-Filename", "x.png")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(png(10)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void raw_파일명은_RFC5987_확장형을_풀어_저장한다() throws Exception {
        byte[] content = png(300);
        String encoded = "UTF-8''" + java.net.URLEncoder.encode("설계 그림+1.png", StandardCharsets.UTF_8)
                .replace("+", "%20");
        long id = body(mvc.perform(internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                        .header("X-Content-Sha256", sha256(content))
                        .header("X-Filename", encoded)
                        .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content))
                .andExpect(status().isOk())).path("attachmentId").asLong();
        assertThat(attachments.findById(id).orElseThrow().getFilename()).isEqualTo("설계 그림+1.png");
    }

    @Test
    void multipart_호환_경로도_import_key로_멱등이다() throws Exception {
        byte[] content = png(700);
        JsonNode first = body(mvc.perform(internal(multipart(BASE + "/pages/{id}/attachments", pageId)
                        .file(new MockMultipartFile("file", "a.png", "image/png", content))
                        .param("checksum", sha256(content)))
                        .header(InternalApi.IMPORT_KEY_HEADER, "mp-1"))
                .andExpect(status().isOk()));
        JsonNode second = body(mvc.perform(internal(multipart(BASE + "/pages/{id}/attachments", pageId)
                        .file(new MockMultipartFile("file", "renamed.png", "image/png", content))
                        .param("checksum", sha256(content)))
                        .header(InternalApi.IMPORT_KEY_HEADER, "mp-1"))
                .andExpect(status().isOk()));
        assertThat(second.path("outcome").asText()).isEqualTo("UNCHANGED");
        assertThat(second.path("attachmentId").asLong()).isEqualTo(first.path("attachmentId").asLong());
    }

    @Test
    void 열린_세션이_없는_id는_404() {
        assertThatThrownBy(() -> uploads.view("00000000-0000-0000-0000-000000000000"))
                .isInstanceOf(com.platform.common.error.NotFoundException.class);
    }

    @Test
    void 로컬_스테이징이_사라지면_파트는_409이고_세션은_FAILED다() throws Exception {
        byte[] content = png(PART + 5);
        String id = begin(content, null, 201).path("uploadId").asText();
        String uploadId = jdbc.queryForObject("select storage_upload_id from import_upload_session where id = ?",
                String.class, id);
        Files.delete(Path.of(filesDir).resolve(".uploads").resolve(uploadId + ".part"));

        putPart(id, 1, slice(content, 1)).andExpect(status().isConflict());

        assertThat(uploads.view(id).status()).isEqualTo("FAILED");
        assertThat(uploads.view(id).failure()).contains("UPLOAD_GONE");
    }

    /** 순서대로 받은 뒤 이미 받은 파트를 다른 내용으로 덮어쓰면, 이어 온 지문을 버리고 다시 읽어 불일치를 잡는다(Codex 61 P1). */
    @Test
    void 받은_파트를_다른_내용으로_덮어쓰면_옛_지문으로_통과하지_않고_422() throws Exception {
        byte[] content = png(2 * PART + 31);
        String id = begin(content, null, 201).path("uploadId").asText();
        for (int n = 1; n <= 3; n++) putPart(id, n, slice(content, n)).andExpect(status().isOk());
        byte[] altered = slice(content, 2);
        altered[100] ^= 0x5a;
        putPart(id, 2, altered).andExpect(status().isOk()); // 파트 지문은 새 내용과 맞다 — 전체 지문만 어긋난다

        mvc.perform(internal(post(BASE + "/uploads/{id}/complete", id)))
                .andExpect(status().isUnprocessableContent());
        assertThat(uploads.view(id).status()).isEqualTo("FAILED");
        assertThat(attachments.findAll()).isEmpty();
    }

    /** 64MiB 초과 비동기 검증도 complete 요청의 색인 보류를 이어받는다(Codex 61 P2). */
    @Test
    void 비동기_검증_스레드도_색인_보류를_지킨다() throws Exception {
        long part = 16L * MIB;
        long size = 5 * part;
        long seed = 88;
        String id = uploads.begin(ACTOR, null, new com.platform.wikibackend.importapi.dto.WikiImportRequests.BeginUpload(
                pageId, "deferred.bin", null, size, SyntheticBytes.sha256(seed, 0, size), part, null)).view().uploadId();
        for (int n : new int[]{2, 1, 3, 4, 5}) {
            long offset = (n - 1) * part;
            uploads.uploadPart(id, n, part, SyntheticBytes.sha256(seed, offset, part),
                    SyntheticBytes.slice(seed, offset, part));
        }
        events.reset();

        com.platform.wikibackend.event.IndexingDeferral.enable(); // complete 요청이 X-Import-Defer-Indexing: true였다
        try {
            assertThat(uploads.complete(id, null).async()).isTrue();
        } finally {
            com.platform.wikibackend.event.IndexingDeferral.clear();
        }

        assertThat(awaitTerminal(id).path("status").asText()).isEqualTo("COMPLETED");
        assertThat(events.events).as("검증 스레드에서도 첨부 색인 이벤트를 보류한다").isEmpty();
    }

    // ── 도우미 ──

    private JsonNode begin(byte[] content, String importKey, int expected) throws Exception {
        MockHttpServletRequestBuilder request = internal(post(BASE + "/uploads"))
                .contentType(MediaType.APPLICATION_JSON).content(beginBody(content).toString());
        if (importKey != null) request.header(InternalApi.IMPORT_KEY_HEADER, importKey);
        return body(mvc.perform(request).andExpect(status().is(expected)));
    }

    private ObjectNode beginBody(byte[] content) {
        ObjectNode body = fixture("upload-begin.request.json");
        body.put("pageId", pageId);
        body.put("filename", "대형 그림.png");
        body.put("sizeBytes", content.length);
        body.put("sha256", sha256(content));
        body.put("partSizeBytes", PART);
        return body;
    }

    private ResultActions putPart(String id, int n, byte[] part) throws Exception {
        return mvc.perform(internal(put(BASE + "/uploads/{id}/parts/{n}", id, n))
                .header("X-Part-Sha256", sha256(part))
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(part));
    }

    private ResultActions raw(byte[] content, String filename, String importKey) throws Exception {
        MockHttpServletRequestBuilder request = internal(put(BASE + "/pages/{id}/attachments/raw", pageId))
                .header("X-Content-Sha256", sha256(content))
                .header("X-Filename", filename.chars().allMatch(c -> c < 128) ? filename
                        : "UTF-8''" + java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20"))
                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(content);
        if (importKey != null) request.header(InternalApi.IMPORT_KEY_HEADER, importKey);
        return mvc.perform(request);
    }

    private JsonNode awaitTerminal(String id) throws Exception {
        for (int i = 0; i < 100; i++) {
            JsonNode view = body(mvc.perform(internal(get(BASE + "/uploads/{id}", id))).andExpect(status().isOk()));
            if (!"VERIFYING".equals(view.path("status").asText())) return view;
            Thread.sleep(100);
        }
        throw new AssertionError("검증이 끝나지 않았습니다: " + id);
    }

    private static byte[] slice(byte[] content, int partNumber) {
        int from = (int) ((partNumber - 1) * PART);
        int to = (int) Math.min(content.length, from + PART);
        return java.util.Arrays.copyOfRange(content, from, to);
    }

    /** PNG 매직 + 시드 바이트 — 서버가 첫 파트에서 형식을 판정한다. */
    private static byte[] png(long size) {
        byte[] out;
        try (InputStream in = SyntheticBytes.of(size, size)) {
            out = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        byte[] magic = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        System.arraycopy(magic, 0, out, 0, Math.min(magic.length, out.length));
        return out;
    }

    private long countStoredFiles() throws IOException {
        try (var files = Files.list(Path.of(filesDir))) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    private static MockHttpServletRequestBuilder internal(MockHttpServletRequestBuilder request) {
        return request.header(InternalApi.TOKEN_HEADER, TOKEN).header(InternalApi.ACTOR_HEADER, ACTOR);
    }

    private static org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder internal(
            org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder request) {
        request.header(InternalApi.TOKEN_HEADER, TOKEN);
        request.header(InternalApi.ACTOR_HEADER, ACTOR);
        return request;
    }

    private JsonNode body(ResultActions result) throws Exception {
        byte[] bytes = result.andReturn().getResponse().getContentAsByteArray();
        return bytes.length == 0 ? json.nullNode() : json.readTree(bytes);
    }

    private ObjectNode fixture(String name) {
        try (InputStream in = getClass().getResourceAsStream("/fixtures/import-api/" + name)) {
            assertThat(in).as("픽스처 없음: " + name).isNotNull();
            return (ObjectNode) json.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static void assertShape(JsonNode actual, JsonNode expected) {
        assertThat(names(actual)).as("응답 필드 집합").isEqualTo(names(expected));
        expected.fieldNames().forEachRemaining(name -> {
            JsonNode e = expected.get(name);
            JsonNode a = actual.get(name);
            if (e.isObject() && a.isObject() && !name.equals("headers") && !name.equals("byImportKey")) {
                assertShape(a, e);
            } else if (e.isArray() && a.isArray() && !e.isEmpty() && !a.isEmpty()
                    && e.get(0).isObject() && a.get(0).isObject()) {
                assertShape(a.get(0), e.get(0));
            }
        });
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        java.util.Collections.sort(names);
        return names;
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
