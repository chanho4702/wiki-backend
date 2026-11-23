package com.platform.wikibackend.importapi.upload;

import com.platform.common.error.ConflictException;
import com.platform.wikibackend.TestPages;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.page.PageDataPurger;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 업로드 세션의 동시성·정리 경계(Codex 69): 검증 임차, 파트 쓰기 잠금, 문서 영구 삭제 시 미완료 업로드 정리, 파트 1 덮어쓰기 형식.
 * 속성은 다른 import 테스트와 같게 둔다(컨텍스트 하나 — 공유 H2 create-drop 문제).
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "platform.wiki.internal-token=test-internal-token")
class ImportUploadConcurrencyTest {

    private static final long ACTOR = 42L;
    private static final long PART = 5L * 1024 * 1024;

    @Autowired ImportUploadService uploads;
    @Autowired ImportUploadPartLockRepository partLocks;
    @Autowired JdbcTemplate jdbc;
    @Autowired SpaceRepository spaces;
    @Autowired PageRepository pages;
    @Autowired AttachmentRepository attachments;
    @Autowired AttachmentVersionRepository attachmentVersions;
    @Autowired PageDataPurger purger;
    @Autowired com.platform.wikibackend.importapi.WikiImportService imports;
    @Autowired PlatformTransactionManager transactions;
    @Value("${platform.wiki.files-dir}") String filesDir;

    long pageId;

    @BeforeEach
    void setUp() {
        jdbc.update("delete from import_upload_part_lock");
        jdbc.update("delete from import_upload_part");
        jdbc.update("delete from import_upload_session");
        jdbc.update("delete from import_origin");
        attachmentVersions.deleteAll();
        attachments.deleteAll();
        TestPages.deleteAll(jdbc);
        spaces.deleteAll();
        long spaceId = spaces.save(Space.of("CON", "동시성", null, ACTOR)).getId();
        pageId = pages.save(Page.of(spaceId, null, "문서", "", ACTOR)).getId();
    }

    @Test
    void 다른_노드가_검증_임차를_쥐고_있으면_검증하지_않고_만료되면_한_번만_등록한다() throws Exception {
        long seed = 31;
        long size = PART + 9;
        String id = uploadAll(seed, size);
        jdbc.update("update import_upload_session set status = 'VERIFYING', verify_owner = 'other-node',"
                + " verify_lease_until = ? where id = ?", Timestamp.from(Instant.now().plusSeconds(600)), id);

        uploads.finish(id, null);
        assertThat(uploads.view(id).status()).as("임차 중이면 손대지 않는다").isEqualTo("VERIFYING");
        assertThat(attachments.findAll()).isEmpty();

        jdbc.update("update import_upload_session set verify_lease_until = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), id);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Void> run = () -> {
                uploads.finish(id, null);
                return null;
            };
            for (var f : pool.invokeAll(List.of(run, run))) f.get();
        } finally {
            pool.shutdownNow();
        }

        assertThat(uploads.view(id).status()).isEqualTo("COMPLETED");
        assertThat(attachments.findAll()).hasSize(1);
        Path stored = Path.of(filesDir).resolve(attachments.findAll().get(0).getStorageKey());
        assertThat(Files.size(stored)).as("이긴 쪽 객체가 남아 있다").isEqualTo(size);
    }

    @Test
    void 같은_파트를_다른_요청이_쓰는_중이면_409이고_잠금이_풀리면_받는다() {
        long seed = 32;
        long size = PART + 3;
        String id = begin(seed, size);
        jdbc.update("insert into import_upload_part_lock (session_id, part_number, token, locked_until) values (?, 1, ?, ?)",
                id, "other-request", Timestamp.from(Instant.now().plusSeconds(600)));

        assertThatThrownBy(() -> put(id, seed, 1, size)).isInstanceOf(ConflictException.class)
                .hasMessageContaining("쓰는 중");

        jdbc.update("update import_upload_part_lock set locked_until = ? where session_id = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), id); // 쓰던 노드가 죽어 기한이 지났다
        put(id, seed, 1, size);
        assertThat(uploads.view(id).receivedParts()).containsExactly(1);
        assertThat(partLocks.findAll()).as("쓰기가 끝나면 잠금을 푼다").isEmpty();
    }

    @Test
    void 문서를_영구_삭제하면_열린_업로드의_스테이징과_세션_행을_함께_치운다() {
        long seed = 33;
        long size = PART + 3;
        String id = begin(seed, size);
        put(id, seed, 1, size);
        String uploadId = jdbc.queryForObject("select storage_upload_id from import_upload_session where id = ?",
                String.class, id);
        Path staging = Path.of(filesDir).resolve(".uploads").resolve(uploadId + ".part");
        assertThat(Files.exists(staging)).isTrue();

        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            purger.purgeDependents(List.of(pageId));
            jdbc.update("delete from page where id = ?", pageId);
        });

        assertThat(Files.exists(staging)).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from import_upload_session where id = ?", Long.class, id)).isZero();
    }

    @Test
    void 파트_1을_다른_형식으로_덮어쓰면_등록_형식도_바뀐다() throws Exception {
        long size = PART + 20;
        byte[] jpeg = SyntheticBytes.slice(34, 0, size).readAllBytes();
        jpeg[0] = (byte) 0xff;
        jpeg[1] = (byte) 0xd8;
        jpeg[2] = (byte) 0xff;
        byte[] png = jpeg.clone();
        byte[] magic = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        System.arraycopy(magic, 0, png, 0, magic.length);
        String id = uploads.begin(ACTOR, null, new WikiImportRequests.BeginUpload(pageId, "그림", null, size,
                sha(jpeg), PART, null)).view().uploadId();

        putBytes(id, 1, java.util.Arrays.copyOfRange(png, 0, (int) PART));   // 처음엔 PNG로 보였다
        putBytes(id, 1, java.util.Arrays.copyOfRange(jpeg, 0, (int) PART));  // 재전송으로 JPEG가 됐다
        putBytes(id, 2, java.util.Arrays.copyOfRange(jpeg, (int) PART, (int) size));

        var done = uploads.complete(id, null);
        assertThat(done.view().status()).isEqualTo("COMPLETED");
        assertThat(attachments.findById(done.view().attachment().attachmentId()).orElseThrow().getContentType())
                .isEqualTo("image/jpeg");
    }

    /** 쓰는 도중 잠금을 다른 요청이 가져가면 연장이 실패해 읽기를 끊고 기록하지 않는다(Codex 71 P2). */
    @Test
    void 스트리밍_중_잠금을_잃으면_쓰기를_끊고_기록하지_않는다() {
        long seed = 35;
        long size = PART + 3;
        String id = begin(seed, size);
        java.time.Duration saved = uploads.partLockRenew;
        uploads.partLockRenew = java.time.Duration.ZERO; // 읽을 때마다 연장 시도
        try {
            java.io.InputStream thief = new java.io.FilterInputStream(SyntheticBytes.slice(seed, 0, PART)) {
                boolean stolen;
                @Override
                public int read(byte[] b, int off, int len) throws java.io.IOException {
                    if (!stolen) { // 첫 읽기 도중 다른 요청이 기한 지난 잠금을 가져갔다
                        stolen = true;
                        jdbc.update("update import_upload_part_lock set token = 'thief', locked_until = ? where session_id = ?",
                                Timestamp.from(Instant.now().plusSeconds(600)), id);
                    }
                    return super.read(b, off, len);
                }
            };
            assertThatThrownBy(() -> uploads.uploadPart(id, 1, PART, SyntheticBytes.sha256(seed, 0, PART), thief))
                    .isInstanceOf(ConflictException.class).hasMessageContaining("겹쳐");
            assertThat(uploads.view(id).receivedParts()).isEmpty();
            assertThat(jdbc.queryForObject("select token from import_upload_part_lock where session_id = ?",
                    String.class, id)).as("가져간 쪽 잠금은 건드리지 않는다").isEqualTo("thief");

            jdbc.update("delete from import_upload_part_lock where session_id = ?", id);
            put(id, seed, 1, size); // 연장이 매번 성공하는 정상 쓰기
            assertThat(uploads.view(id).receivedParts()).containsExactly(1);
        } finally {
            uploads.partLockRenew = saved;
        }
    }

    /** 같은 키로 raw가 먼저 등록돼 세션이 그 첨부로 끝나면, 세션의 완성 객체는 아무도 안 가리키므로 지운다(Codex 71 P2). */
    @Test
    void 같은_키로_다른_입구가_이기면_세션의_완성_객체를_지운다() throws Exception {
        long seed = 36;
        long size = PART + 7;
        String key = "same-key-" + seed;
        String id = uploads.begin(ACTOR, key, new WikiImportRequests.BeginUpload(pageId, "f.bin", null, size,
                SyntheticBytes.sha256(seed, 0, size), PART, null)).view().uploadId();
        put(id, seed, 1, size);
        put(id, seed, 2, size);
        String sessionKey = jdbc.queryForObject("select storage_key from import_upload_session where id = ?",
                String.class, id);
        long rawId = imports.registerRaw(ACTOR, pageId, "f.bin", SyntheticBytes.sha256(seed, 0, size), key, size,
                SyntheticBytes.of(seed, size)).attachmentId();

        var done = uploads.complete(id, null);

        assertThat(done.view().attachment().attachmentId()).isEqualTo(rawId);
        assertThat(attachments.findAll()).hasSize(1);
        assertThat(Files.exists(Path.of(filesDir).resolve(sessionKey))).as("세션 객체는 남지 않는다").isFalse();
    }

    private String uploadAll(long seed, long size) {
        String id = begin(seed, size);
        put(id, seed, 1, size);
        put(id, seed, 2, size);
        return id;
    }

    private String begin(long seed, long size) {
        return uploads.begin(ACTOR, null, new WikiImportRequests.BeginUpload(pageId, "f.bin", null, size,
                SyntheticBytes.sha256(seed, 0, size), PART, null)).view().uploadId();
    }

    private void put(String id, long seed, int n, long size) {
        long offset = (n - 1) * PART;
        long length = Math.min(PART, size - offset);
        uploads.uploadPart(id, n, length, SyntheticBytes.sha256(seed, offset, length),
                SyntheticBytes.slice(seed, offset, length));
    }

    private void putBytes(String id, int n, byte[] part) {
        uploads.uploadPart(id, n, part.length, sha(part), new java.io.ByteArrayInputStream(part));
    }

    private static String sha(byte[] b) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
