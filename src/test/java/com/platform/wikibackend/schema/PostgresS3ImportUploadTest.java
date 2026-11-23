package com.platform.wikibackend.schema;

import com.platform.wikibackend.PostgresTestSupport;
import com.platform.wikibackend.attachment.AttachmentStorageRouter;
import com.platform.wikibackend.attachment.S3PartPresigner;
import com.platform.wikibackend.common.IntegrityMismatchException;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.importapi.WikiImportService;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.importapi.upload.ImportUploadService;
import com.platform.wikibackend.importapi.upload.UploadModeResolver;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import com.platform.wikibackend.support.SyntheticBytes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 운영 저장소(s3mock)에서 업로드 모드 판정과 두 모드의 실제 전송(WIKI-2 D-01) — 실 PG + 실 s3mock.
 *
 * - 자동 판정: 위키가 presign 왕복 프로브를 해서 되면 presigned, 안 되면 proxy로 강등하고 사유를 storage-info에 싣는다.
 * - presigned: 엔진 역할(HTTP 클라이언트)이 저장소 URL로 직접 PUT — 위키는 파트를 받지 않는다(import_upload_part 0행).
 * - 강등: 엔진 요청(uploadMode=proxy)·파트 단위(mode=proxy)·프로브 실패 세 경로 모두 같은 계약으로 끝까지 간다.
 */
class PostgresS3ImportUploadTest extends PostgresTestSupport {

    private static final String BUCKET = "wiki-import-e2e";
    private static final long ACTOR = 1L;
    private static final long PART = 5L * 1024 * 1024;
    private static final AtomicInteger SEQ = new AtomicInteger();

    static final GenericContainer<?> S3MOCK = new GenericContainer<>(DockerImageName.parse("adobe/s3mock:5.1.0"))
            .withExposedPorts(9090)
            .withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", BUCKET);

    static {
        S3MOCK.start();
    }

    @DynamicPropertySource
    static void s3(DynamicPropertyRegistry registry) {
        registry.add("platform.wiki.storage.write-backend", () -> "s3");
        registry.add("platform.wiki.storage.s3.enabled", () -> "true");
        registry.add("platform.wiki.storage.s3.bucket", () -> BUCKET);
        registry.add("platform.wiki.storage.s3.region", () -> "ap-northeast-2");
        registry.add("platform.wiki.storage.s3.endpoint", PostgresS3ImportUploadTest::endpoint);
        registry.add("platform.wiki.storage.s3.path-style-access", () -> "true");
        registry.add("platform.wiki.storage.s3.access-key", () -> "test");
        registry.add("platform.wiki.storage.s3.secret-key", () -> "test");
        registry.add("platform.wiki.storage.s3.emulator", () -> "true");
    }

    static String endpoint() {
        return "http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090);
    }

    @Autowired SpaceRepository spaces;
    @Autowired PageRepository pages;
    @Autowired JdbcTemplate jdbc;
    @Autowired ImportUploadService uploads;
    @Autowired WikiImportService imports;
    @Autowired UploadModeResolver modes;
    @Autowired AttachmentStorageRouter storage;
    @Autowired ObjectProvider<Clock> clock;
    @Autowired com.platform.wikibackend.page.PageDataPurger purger;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    final HttpClient http = HttpClient.newHttpClient();
    long pageId;

    @BeforeEach
    void setUp() {
        long spaceId = spaces.save(Space.of("s3i" + SEQ.incrementAndGet() + "-" + System.nanoTime(), "S3 이관",
                null, ACTOR)).getId();
        pageId = pages.save(Page.of(spaceId, null, "첨부", "", ACTOR)).getId();
    }

    @Test
    void s3mock에서는_presign_왕복이_되어_presigned가_기본이고_storage_info가_판정과_사유를_알린다() {
        modes.invalidate();
        WikiImportResponses.StorageInfo info = imports.storageInfo();

        assertThat(info.writeBackend()).isEqualTo("S3");
        assertThat(info.emulator()).isTrue();
        assertThat(info.defaultUploadMode()).isEqualTo("presigned");
        assertThat(info.uploadModes()).containsExactly("presigned", "proxy");
        assertThat(info.uploadModeReason()).contains("presign 왕복 성공");
        assertThat(info.presignOrigin()).isEqualTo(endpoint());
        assertThat(info.presignTtlSeconds()).isEqualTo(900);
    }

    @Test
    void presigned_세션은_엔진이_저장소로_직접_올리고_위키는_파트를_받지_않은_채_검증해_완료한다() throws Exception {
        long seed = 1000 + SEQ.get();
        long size = 2 * PART + 55;
        var view = uploads.begin(ACTOR, "s3-presigned-" + seed, begin(size, seed, null)).view();
        assertThat(view.mode()).isEqualTo("presigned");
        assertThat(view.targets()).hasSize(3);
        assertThat(view.targets().get(0).url()).startsWith(endpoint() + "/" + BUCKET + "/");
        assertThat(view.targets().get(0).expiresAt()).isNotNull();

        putDirect(view.targets().get(0), seed, 1, size);
        putDirect(view.targets().get(1), seed, 2, size);
        // 재개 판정: presigned는 저장소 ListParts가 정본이다
        var resumed = uploads.begin(ACTOR, "s3-presigned-" + seed, begin(size, seed, null)).view();
        assertThat(resumed.uploadId()).isEqualTo(view.uploadId());
        assertThat(resumed.receivedParts()).containsExactly(1, 2);
        assertThat(resumed.targets()).extracting(WikiImportResponses.PartTarget::partNumber).containsExactly(3);
        putDirect(resumed.targets().get(0), seed, 3, size);

        var done = uploads.complete(view.uploadId(), null);

        assertThat(done.async()).isFalse(); // 64MiB 이하 — 요청 안에서 재읽기 검증
        assertThat(done.view().status()).isEqualTo("COMPLETED");
        assertThat(done.view().attachment().sha256()).isEqualTo(SyntheticBytes.sha256(seed, 0, size));
        assertThat(jdbc.queryForObject("select count(*) from import_upload_part where session_id = ?", Long.class,
                view.uploadId())).as("바이트가 위키를 지나지 않았다").isZero();
    }

    @Test
    void presigned_세션도_파트_단위로_proxy로_강등해_섞어_올릴_수_있다() throws Exception {
        long seed = 2000 + SEQ.get();
        long size = PART + 9;
        var view = uploads.begin(ACTOR, null, begin(size, seed, null)).view();
        putDirect(view.targets().get(0), seed, 1, size);

        var proxy = uploads.targets(view.uploadId(), List.of(2), "proxy").targets().get(0);
        assertThat(proxy.url()).isEqualTo("/internal/wiki/import/uploads/" + view.uploadId() + "/parts/2");
        uploads.uploadPart(view.uploadId(), 2, size - PART, SyntheticBytes.sha256(seed, PART, size - PART),
                SyntheticBytes.slice(seed, PART, size - PART));

        var done = uploads.complete(view.uploadId(), null);
        assertThat(done.view().status()).isEqualTo("COMPLETED");
        assertThat(done.view().attachment().sha256()).isEqualTo(SyntheticBytes.sha256(seed, 0, size));
    }

    @Test
    void 엔진이_proxy를_요청하면_s3에서도_위키_중계로_연다() {
        long seed = 3000 + SEQ.get();
        long size = PART + 1;
        var view = uploads.begin(ACTOR, null, begin(size, seed, "proxy")).view();
        assertThat(view.mode()).isEqualTo("proxy");
        assertThat(view.targets().get(0).url()).startsWith("/internal/wiki/import/uploads/");
        for (int n = 1; n <= 2; n++) {
            long offset = (n - 1) * PART;
            long length = Math.min(PART, size - offset);
            uploads.uploadPart(view.uploadId(), n, length, SyntheticBytes.sha256(seed, offset, length),
                    SyntheticBytes.slice(seed, offset, length));
        }
        assertThat(uploads.complete(view.uploadId(), null).view().status()).isEqualTo("COMPLETED");
    }

    @Test
    void 엔진이_보낸_ETag가_저장소와_다르면_422이고_세션은_열린_채로_남는다() throws Exception {
        long seed = 4000 + SEQ.get();
        long size = PART + 3;
        var view = uploads.begin(ACTOR, null, begin(size, seed, null)).view();
        putDirect(view.targets().get(0), seed, 1, size);
        putDirect(view.targets().get(1), seed, 2, size);

        assertThatThrownBy(() -> uploads.complete(view.uploadId(), new WikiImportRequests.CompleteUpload(
                List.of(new WikiImportRequests.CompletedPartRef(1, null, "\"deadbeef\"")))))
                .isInstanceOf(IntegrityMismatchException.class);
        assertThat(uploads.view(view.uploadId()).status()).isEqualTo("OPEN");
    }

    /**
     * presign이 안 되는 저장소(서명 endpoint에 닿지 않음·호환 안 됨)면 자동으로 proxy — 사유가 남는다. 같은 저장소에서 proxy
     * 업로드가 끝까지 되는 것은 위 "엔진이 proxy를 요청" 테스트가 보인다.
     */
    @Test
    void presign_왕복이_실패하면_proxy로_강등하고_사유를_남긴다() {
        URI dead = URI.create("http://127.0.0.1:1");
        S3PartPresigner broken = new S3PartPresigner(S3Presigner.builder().endpointOverride(dead)
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build(), dead);
        ObjectProvider<S3PartPresigner> provider = new org.springframework.beans.factory.support.StaticListableBeanFactory(
                java.util.Map.of("broken", broken)).getBeanProvider(S3PartPresigner.class);
        UploadModeResolver resolver = new UploadModeResolver(storage, provider, "auto", clock);

        UploadModeResolver.Decision decision = resolver.current();

        assertThat(decision.mode()).isEqualTo("proxy");
        assertThat(decision.available()).containsExactly("proxy");
        assertThat(decision.reason()).startsWith("presign 왕복 실패로 강등");
        broken.close();
    }

    /**
     * 저장소가 미완료 업로드를 먼저 지운 경우(MinIO stale_uploads_expiry 24h 기본 < 위키 TTL 72h — ops 실측): 503이 아니라
     * 409 + 세션 FAILED(UPLOAD_GONE)로 닫고, 같은 키로 다시 열면 새 세션이 열린다. 503이면 엔진이 죽은 세션에 영원히 재시도한다.
     */
    @Test
    void 저장소가_업로드를_먼저_지우면_proxy_파트는_409이고_세션은_FAILED_같은_키로_새_세션이_열린다() {
        long seed = 5000 + SEQ.get();
        long size = PART + 11;
        String key = "s3-gone-" + seed;
        var view = uploads.begin(ACTOR, key, begin(size, seed, "proxy")).view();
        storage.abortMultipart(targetOf(view.uploadId())); // 저장소 쪽 정리

        assertThatThrownBy(() -> uploads.uploadPart(view.uploadId(), 1, PART, SyntheticBytes.sha256(seed, 0, PART),
                SyntheticBytes.slice(seed, 0, PART)))
                .isInstanceOf(com.platform.common.error.ConflictException.class)
                .hasMessageContaining("UPLOAD_GONE");
        assertThat(uploads.view(view.uploadId()).status()).isEqualTo("FAILED");

        var fresh = uploads.begin(ACTOR, key, begin(size, seed, "proxy"));
        assertThat(fresh.created()).isTrue();
        assertThat(fresh.view().uploadId()).isNotEqualTo(view.uploadId());
    }

    @Test
    void presigned_세션의_업로드가_저장소에서_사라지면_조회는_FAILED_완료는_409() throws Exception {
        long seed = 6000 + SEQ.get();
        long size = PART + 13;
        var view = uploads.begin(ACTOR, null, begin(size, seed, null)).view();
        putDirect(view.targets().get(0), seed, 1, size);
        storage.abortMultipart(targetOf(view.uploadId()));

        assertThat(uploads.view(view.uploadId()).status()).isEqualTo("FAILED");
        assertThat(uploads.view(view.uploadId()).failure()).contains("UPLOAD_GONE");

        var other = uploads.begin(ACTOR, null, begin(size, seed + 1, null)).view();
        putDirect(other.targets().get(0), seed + 1, 1, size);
        putDirect(other.targets().get(1), seed + 1, 2, size);
        storage.abortMultipart(targetOf(other.uploadId()));
        assertThatThrownBy(() -> uploads.complete(other.uploadId(), null))
                .isInstanceOf(com.platform.common.error.ConflictException.class)
                .hasMessageContaining("UPLOAD_GONE");
    }

    /** presigned는 바이트가 위키를 지나지 않는다 — 형식은 완료 후 재읽기에서 판정해야 이미지가 인라인으로 보인다(Codex 61 P1). */
    @Test
    void presigned로_올린_PNG도_형식이_image_png로_등록된다() throws Exception {
        long size = PART + 40;
        byte[] content = new byte[(int) size];
        new java.util.Random(7).nextBytes(content);
        byte[] magic = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        System.arraycopy(magic, 0, content, 0, magic.length);
        String sha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
        var view = uploads.begin(ACTOR, null, new WikiImportRequests.BeginUpload(pageId, "그림.png", null, size, sha,
                PART, null)).view();
        assertThat(view.mode()).isEqualTo("presigned");
        for (var target : view.targets()) {
            int from = (int) ((target.partNumber() - 1) * PART);
            int to = (int) Math.min(size, from + PART);
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target.url()))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(content, from, to - from));
            target.headers().forEach(request::header);
            assertThat(http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
        }

        var done = uploads.complete(view.uploadId(), null);

        assertThat(jdbc.queryForObject("select content_type from attachment where id = ?", String.class,
                done.view().attachment().attachmentId())).isEqualTo("image/png");
    }

    /** presigned 파트는 위키를 지나지 않는다 — 저장소에 파트가 보이면 TTL을 늘린다(Codex 69 P2). */
    @Test
    void presigned_세션도_파트가_보이면_만료를_늘린다() throws Exception {
        long seed = 7000 + SEQ.get();
        long size = PART + 5;
        var view = uploads.begin(ACTOR, null, begin(size, seed, null)).view();
        java.sql.Timestamp soon = java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(60));
        jdbc.update("update import_upload_session set expires_at = ? where id = ?", soon, view.uploadId());
        putDirect(view.targets().get(0), seed, 1, size);

        var polled = uploads.view(view.uploadId());

        assertThat(polled.expiresAt()).isAfter(java.time.Instant.now().plus(java.time.Duration.ofHours(71)));
        assertThat(jdbc.queryForObject("select expires_at from import_upload_session where id = ?",
                java.sql.Timestamp.class, view.uploadId()).toInstant())
                .isAfter(java.time.Instant.now().plus(java.time.Duration.ofHours(71)));
    }

    /**
     * 버전 관리 버킷: 확정이 준 버전을 세션에 남기고, 영구 삭제 정리가 그 버전을 정확히 지운다 — 버전 없이 지우면 삭제 마커만
     * 생기고 데이터 버전이 남는다(Codex 71 P2).
     */
    @Test
    void 버전_관리_버킷에서는_확정_버전을_기록하고_정리가_그_버전을_정확히_지운다() throws Exception {
        try (software.amazon.awssdk.services.s3.S3Client s3 = software.amazon.awssdk.services.s3.S3Client.builder()
                .endpointOverride(URI.create(endpoint())).region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build()).build()) {
            versioning(s3, software.amazon.awssdk.services.s3.model.BucketVersioningStatus.ENABLED);
            try {
                long seed = 8000 + SEQ.get();
                long size = PART + 21;
                // ① 정상 완료 — 확정 버전이 세션에 남는다
                var view = uploads.begin(ACTOR, null, begin(size, seed, "proxy")).view();
                uploadProxy(view.uploadId(), seed, size);
                uploads.complete(view.uploadId(), null);
                assertThat(jdbc.queryForObject("select completed_version from import_upload_session where id = ?",
                        String.class, view.uploadId())).isNotBlank();

                // ② 확정까지 됐지만 등록 전(VERIFYING)인 세션의 문서를 영구 삭제 — 그 버전이 사라지고 마커도 남지 않는다
                long seed2 = seed + 1;
                var other = uploads.begin(ACTOR, null, begin(size, seed2, "proxy")).view();
                uploadProxy(other.uploadId(), seed2, size);
                var target = targetOf(other.uploadId());
                var completed = storage.completeMultipart(target, jdbc.query(
                        "select part_number, etag from import_upload_part where session_id = ? order by part_number",
                        (rs, i) -> new com.platform.wikibackend.attachment.CompletedPart(rs.getInt(1), rs.getString(2)),
                        other.uploadId()));
                assertThat(completed.version()).isNotBlank();
                jdbc.update("update import_upload_session set status = 'VERIFYING', completed_version = ? where id = ?",
                        completed.version(), other.uploadId());

                new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(st -> {
                    purger.purgeDependents(List.of(pageId));
                    jdbc.update("delete from page where id = ?", pageId);
                });

                var versions = s3.listObjectVersions(b -> b.bucket(BUCKET).prefix(target.key()));
                assertThat(versions.versions()).as("데이터 버전이 지워졌다").isEmpty();
                assertThat(versions.deleteMarkers()).as("삭제 마커가 아니라 정확한 버전 삭제").isEmpty();
            } finally {
                versioning(s3, software.amazon.awssdk.services.s3.model.BucketVersioningStatus.SUSPENDED);
            }
        }
    }

    private static void versioning(software.amazon.awssdk.services.s3.S3Client s3,
                                   software.amazon.awssdk.services.s3.model.BucketVersioningStatus status) {
        s3.putBucketVersioning(b -> b.bucket(BUCKET).versioningConfiguration(v -> v.status(status)));
    }

    private void uploadProxy(String uploadId, long seed, long size) {
        for (int n = 1; n <= 2; n++) {
            long offset = (n - 1) * PART;
            long length = Math.min(PART, size - offset);
            uploads.uploadPart(uploadId, n, length, SyntheticBytes.sha256(seed, offset, length),
                    SyntheticBytes.slice(seed, offset, length));
        }
    }

    private com.platform.wikibackend.attachment.MultipartTarget targetOf(String uploadId) {
        return jdbc.queryForObject("select storage_bucket, storage_key, storage_upload_id from import_upload_session where id = ?",
                (rs, i) -> new com.platform.wikibackend.attachment.MultipartTarget(
                        com.platform.wikibackend.attachment.StorageBackend.S3, rs.getString(1), rs.getString(2),
                        rs.getString(3)), uploadId);
    }

    private WikiImportRequests.BeginUpload begin(long size, long seed, String mode) {
        return new WikiImportRequests.BeginUpload(pageId, "e2e.bin", null, size, SyntheticBytes.sha256(seed, 0, size),
                PART, mode);
    }

    /** 엔진 역할 — 위키가 준 불투명 대상(method·url·headers)대로 그대로 보낸다. */
    private void putDirect(WikiImportResponses.PartTarget target, long seed, int n, long size) throws Exception {
        long offset = (n - 1) * PART;
        long length = Math.min(PART, size - offset);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target.url()))
                .method(target.method(), HttpRequest.BodyPublishers.fromPublisher(
                        HttpRequest.BodyPublishers.ofInputStream(() -> SyntheticBytes.slice(seed, offset, length)), length));
        target.headers().forEach(request::header);
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("presigned PUT: " + response.body()).isEqualTo(200);
    }
}
