package com.platform.wikibackend.schema;

import com.platform.wikibackend.PostgresTestSupport;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.importapi.ImportSpaceService;
import com.platform.wikibackend.importapi.WikiImportService;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.importapi.upload.ImportUploadService;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import com.platform.wikibackend.support.SyntheticBytes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 이관 import 경로(WIKI-2 V46·V47)가 실제 PostgreSQL 스키마에서 도는가 — CHECK·부분 유니크 인덱스·행 잠금·
 * 서브쿼리 집계는 H2에서 검증되지 않는다. 동시 요청이 같은 원본을 두 벌로 만들지 않는 것도 여기서 본다.
 */
class PostgresImportApiTest extends PostgresTestSupport {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final long ACTOR = 1L;
    private static final long PART = 5L * 1024 * 1024;

    @Autowired SpaceRepository spaces;
    @Autowired PageRepository pages;
    @Autowired JdbcTemplate jdbc;
    @Autowired ImportUploadService uploads;
    @Autowired WikiImportService imports;
    @Autowired ImportSpaceService importSpaces;
    @Autowired com.platform.wikibackend.page.TrashService trash;
    @Autowired com.platform.wikibackend.page.PageMoveService moves;

    long spaceId;
    long pageId;

    @BeforeEach
    void setUp() {
        spaceId = spaces.save(Space.of("pgimp" + SEQ.incrementAndGet() + "-" + System.nanoTime(), "PG 이관", null, ACTOR)).getId();
        pageId = pages.save(Page.of(spaceId, null, "첨부", "", ACTOR)).getId();
    }

    @Test
    void 업로드_세션이_열기부터_완료까지_운영_스키마에서_돈다() {
        long size = 2 * PART + 17;
        long seed = SEQ.get();
        var begun = uploads.begin(ACTOR, "pg-up-" + seed, new WikiImportRequests.BeginUpload(pageId, "pg.bin", null,
                size, SyntheticBytes.sha256(seed, 0, size), PART, null));
        String id = begun.view().uploadId();
        assertThat(importSpaces.stats(spaceId).openUploadSessions()).isEqualTo(1);

        for (int n = 1; n <= 3; n++) {
            long offset = (n - 1) * PART;
            long length = Math.min(PART, size - offset);
            uploads.uploadPart(id, n, length, SyntheticBytes.sha256(seed, offset, length),
                    SyntheticBytes.slice(seed, offset, length));
        }
        var done = uploads.complete(id, null);

        assertThat(done.view().status()).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select checksum_sha256 from attachment where id = ?", String.class,
                done.view().attachment().attachmentId())).isEqualTo(SyntheticBytes.sha256(seed, 0, size));
        assertThat(importSpaces.stats(spaceId).openUploadSessions()).isZero();
        assertThat(importSpaces.stats(spaceId).attachmentBytes()).isEqualTo(size);
    }

    @Test
    void 같은_키로_동시에_세션을_열어도_하나로_수렴한다() throws Exception {
        long size = PART + 1;
        String sha = SyntheticBytes.sha256(5, 0, size);
        String key = "pg-race-" + SEQ.incrementAndGet();
        Callable<String> open = () -> uploads.begin(ACTOR, key,
                new WikiImportRequests.BeginUpload(pageId, "r.bin", null, size, sha, PART, null)).view().uploadId();

        List<String> ids = runTwice(open);

        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(jdbc.queryForObject("select count(*) from import_upload_session where import_key = ? and status = 'OPEN'",
                Long.class, key)).isEqualTo(1);
    }

    @Test
    void 같은_키_댓글을_동시에_보내도_하나다() throws Exception {
        String key = "pg-comment-" + SEQ.incrementAndGet();
        var req = new WikiImportRequests.CreateComment(null, null, "원본", "본문", Instant.parse("2020-01-01T00:00:00Z"));
        Callable<Long> call = () -> imports.createComment(ACTOR, pageId, req, key).commentId();

        List<Long> ids = runTwice(call);

        assertThat(ids.get(0)).isEqualTo(ids.get(1));
        assertThat(jdbc.queryForObject("select count(*) from page_comment where page_id = ?", Long.class, pageId))
                .isEqualTo(1);
    }

    @Test
    void 이력_자리_청크는_운영_스키마에서_채워지고_같은_자리_동시_요청도_한_줄이다() throws Exception {
        var created = imports.createPage(ACTOR, new WikiImportRequests.CreatePage(spaceId, null,
                "pg-slots-" + SEQ.incrementAndGet(), null, "이력", "현재", Instant.parse("2020-01-01T00:00:00Z"),
                Instant.parse("2021-01-01T00:00:00Z"), null, "원본 작성자", null, null, List.of(), null, 2));
        long id = created.pageId();
        var batch = new WikiImportRequests.RevisionBatch(List.of(new WikiImportRequests.HistoryRevision(
                1, null, "첫 판", null, "편집자", Instant.parse("2020-01-01T00:00:00Z"), null)));

        List<WikiImportResponses.RevisionBatchWritten> results = runTwice(() -> imports.writeRevisions(id, batch));

        assertThat(results).extracting(r -> r.results().get(0).outcome())
                .containsExactlyInAnyOrder("CREATED", "EXISTING");
        assertThat(jdbc.queryForObject("select count(*) from page_revision where page_id = ? and version = 1",
                Long.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select import_history_slots from page where id = ?", Integer.class, id))
                .isEqualTo(2);
        assertThat(importSpaces.stats(spaceId).revisionCount()).isEqualTo(2); // 1번 자리 + 현재본(3)
    }

    @Test
    void 원본_삭제_전파와_대조_키셋이_운영_스키마에서_돈다() {
        String key = "pg-trash-" + SEQ.incrementAndGet();
        long id = imports.createPage(ACTOR, new WikiImportRequests.CreatePage(spaceId, null, key, null, "지울 문서", "",
                Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2021-01-01T00:00:00Z"), null, "원본", null, null,
                List.of(), null, 0)).pageId();
        byte[] bytes = "pg".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        imports.registerRaw(ACTOR, id, "a.txt", sha(bytes), key + ":att", bytes.length,
                new java.io.ByteArrayInputStream(bytes));

        assertThat(importSpaces.importedPages(spaceId, null, null).pages())
                .extracting(WikiImportResponses.ImportedPageItem::importKey).contains(key);
        assertThat(importSpaces.importedAttachments(spaceId, null, null, null).attachments())
                .extracting(WikiImportResponses.ImportedAttachmentItem::importKey).containsExactly(key + ":att");

        assertThat(trash.trashImported(ACTOR, id, key, false).outcome()).isEqualTo("TRASHED");
        assertThat(trash.trashImported(ACTOR, id, key, false).outcome()).isEqualTo("ALREADY_TRASHED");
        assertThat(importSpaces.importedPages(spaceId, null, null).pages())
                .extracting(WikiImportResponses.ImportedPageItem::pageId).doesNotContain(id);
        assertThat(importSpaces.stats(spaceId).attachmentCount()).isZero(); // 휴지통 문서의 첨부는 세지 않는다
    }

    @Test
    void 이관_문서_이동이_운영_스키마에서_돈다() {
        long parent = imports.createPage(ACTOR, page("pg-mv-p-" + SEQ.incrementAndGet())).pageId();
        long child = imports.createPage(ACTOR, page("pg-mv-c-" + SEQ.incrementAndGet())).pageId();

        var moved = moves.moveImported(ACTOR, child, parent, 0, null);
        var again = moves.moveImported(ACTOR, child, parent, 0, null);

        assertThat(moved.outcome()).isEqualTo("MOVED");
        assertThat(again.outcome()).isEqualTo("UNCHANGED");
        assertThat(jdbc.queryForObject("select parent_id from page where id = ?", Long.class, child)).isEqualTo(parent);
    }

    private WikiImportRequests.CreatePage page(String key) {
        return new WikiImportRequests.CreatePage(spaceId, null, key, null, "이동 " + key, "",
                Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2021-01-01T00:00:00Z"), null, "원본", null, null,
                List.of(), null, 0);
    }

    private static String sha(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> List<T> runTwice(Callable<T> call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<T>> futures = pool.invokeAll(List.of(call, call));
            return List.of(futures.get(0).get(), futures.get(1).get());
        } finally {
            pool.shutdownNow();
        }
    }
}
