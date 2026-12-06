package com.platform.wikibackend.attachment;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.PutBucketVersioningRequest;
import software.amazon.awssdk.services.s3.model.VersioningConfiguration;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class S3AttachmentStorageIntegrationTest {

    private static final String BUCKET = "wiki-integration";

    @Container
    static final GenericContainer<?> S3MOCK = new GenericContainer<>(DockerImageName.parse("adobe/s3mock:5.1.0"))
            .withExposedPorts(9090)
            .withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", BUCKET);

    @Test
    void 한_노드가_저장한_버전_객체를_독립된_다른_노드가_조회_삭제한다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client writerClient = newClient(endpoint);
             S3Client readerClient = newClient(endpoint)) {
            writerClient.putBucketVersioning(PutBucketVersioningRequest.builder()
                    .bucket(BUCKET)
                    .versioningConfiguration(VersioningConfiguration.builder()
                            .status(BucketVersioningStatus.ENABLED)
                            .build())
                    .build());
            S3AttachmentStorage writerNode = new S3AttachmentStorage(writerClient, BUCKET);
            S3AttachmentStorage readerNode = new S3AttachmentStorage(readerClient, BUCKET);
            byte[] bytes = new byte[]{1, 2, 3, 4};

            StoredObject stored = writerNode.store(new ByteArrayInputStream(bytes), bytes.length, "image/png");

            assertThat(stored.bucket()).isEqualTo(BUCKET);
            assertThat(stored.version()).isNotBlank();
            assertThat(readerNode.open(stored.bucket(), stored.key(), stored.version()).getContentAsByteArray())
                    .containsExactly(bytes);
            assertThat(readerNode.delete(stored.bucket(), stored.key(), stored.version())).isTrue();
        }
    }

    /** 동영상 탐색(HTTP Range)용 부분 읽기 — 실제 S3 API(s3mock)에서 요청한 구간만 온다. */
    @Test
    void 부분_읽기는_요청한_바이트_구간만_돌려준다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client client = newClient(endpoint)) {
            client.createBucket(b -> b.bucket("wiki-range"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-range");
            byte[] bytes = new byte[4096];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * 31);
            StoredObject stored = storage.store(new ByteArrayInputStream(bytes), bytes.length, "video/mp4");

            try (java.io.InputStream in = storage.openRange(stored.bucket(), stored.key(), stored.version(), 1000, 24)) {
                assertThat(in.readAllBytes()).containsExactly(java.util.Arrays.copyOfRange(bytes, 1000, 1024));
            }
            try (java.io.InputStream in = storage.openRange(stored.bucket(), stored.key(), stored.version(),
                    4090, 6)) {
                assertThat(in.readAllBytes()).containsExactly(java.util.Arrays.copyOfRange(bytes, 4090, 4096));
            }
        }
    }

    /**
     * 고아 리포트용 전수 목록 — 페이지 경계를 넘어 키 오름차순으로 끝까지 흘리고, sink가 false면 멈춘다.
     * 페이지 크기를 2로 줄여 continuation token 경로를 실제로 탄다.
     */
    @Test
    void 버킷_전체를_페이지_넘어_키_순으로_흘리고_sink가_멈추면_멈춘다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client client = newClient(endpoint)) {
            client.createBucket(b -> b.bucket("wiki-inventory"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-inventory", 2);
            List<String> stored = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                byte[] bytes = new byte[i + 1];
                stored.add(storage.store(new ByteArrayInputStream(bytes), bytes.length, "image/png").key());
            }
            stored.sort(null);

            List<ListedObject> all = new ArrayList<>();
            storage.forEachObject(o -> all.add(o));

            assertThat(storage.bucket()).isEqualTo("wiki-inventory");
            assertThat(all).extracting(ListedObject::key).containsExactlyElementsOf(stored);
            assertThat(all).allSatisfy(o -> {
                assertThat(o.size()).isPositive();
                assertThat(o.lastModified()).isNotNull();
            });

            List<String> firstThree = new ArrayList<>();
            storage.forEachObject(o -> {
                firstThree.add(o.key());
                return firstThree.size() < 3;
            });
            assertThat(firstThree).containsExactlyElementsOf(stored.subList(0, 3));
        }
    }

    /**
     * 운영 저장소(s3mock)에서 멀티파트가 실제로 도는지(WIKI-2 W2) — 5MiB 파트 2개 + 꼬리 파트,
     * 순서 없이 보내고 2번은 재전송. 확정한 객체가 원본과 바이트 단위로 같아야 한다.
     */
    @Test
    void 멀티파트_업로드를_순서_없이_보내고_재전송해도_확정본이_원본과_같다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client client = newClient(endpoint)) {
            client.createBucket(b -> b.bucket("wiki-multipart"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-multipart");
            long part = 5L * 1024 * 1024;
            long size = 2 * part + 777;
            MultipartTarget target = storage.beginMultipart("application/octet-stream");
            java.util.Map<Integer, String> etags = new java.util.TreeMap<>();
            for (int n : new int[]{2, 3, 1, 2}) {
                long offset = (n - 1) * part;
                long length = n == 3 ? size - 2 * part : part;
                try (java.io.InputStream in = com.platform.wikibackend.support.SyntheticBytes.slice(11, offset, length)) {
                    etags.put(n, storage.uploadPart(target, n, offset, in, length));
                }
            }
            assertThat(etags.values()).allSatisfy(e -> assertThat(e).isNotBlank());

            StoredObject stored = storage.completeMultipart(target, etags.entrySet().stream()
                    .map(e -> new CompletedPart(e.getKey(), e.getValue())).toList());

            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256");
            long read = 0;
            try (java.io.InputStream in = storage.open(stored.bucket(), stored.key(), stored.version()).getInputStream()) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) { d.update(buf, 0, n); read += n; }
            }
            assertThat(read).isEqualTo(size);
            assertThat(java.util.HexFormat.of().formatHex(d.digest()))
                    .isEqualTo(com.platform.wikibackend.support.SyntheticBytes.sha256(11, 0, size));
        }
    }

    @Test
    void 멀티파트를_중단하면_완성할_수_없고_다시_중단해도_무해하다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client client = newClient(endpoint)) {
            client.createBucket(b -> b.bucket("wiki-multipart-abort"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-multipart-abort");
            MultipartTarget target = storage.beginMultipart(null);
            String etag;
            try (java.io.InputStream in = com.platform.wikibackend.support.SyntheticBytes.slice(3, 0, 1024)) {
                etag = storage.uploadPart(target, 1, 0, in, 1024);
            }

            storage.abortMultipart(target);
            storage.abortMultipart(target);

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.completeMultipart(target, List.of(new CompletedPart(1, etag))))
                    .isInstanceOf(MultipartGoneException.class); // 일시 장애(503)가 아니라 "업로드 없음" — 세션을 새로 열어야 한다
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> storage.listParts(target))
                    .isInstanceOf(MultipartGoneException.class);
        }
    }

    /**
     * presigned 파트(WIKI-2 D-01)가 운영 저장소(s3mock)에서 왕복하는가 — 서명 URL로 PUT, ListParts로 진행 확인, 완료.
     * 이 결과가 storage-info의 모드 판정(프로브)과 같아야 한다(UploadModeResolver가 같은 왕복을 한다).
     */
    @Test
    void presigned_파트를_HTTP로_올리고_ListParts로_확인한_뒤_완료한다() throws Exception {
        URI endpoint = URI.create("http://" + S3MOCK.getHost() + ":" + S3MOCK.getMappedPort(9090));
        try (S3Client client = newClient(endpoint);
             S3PartPresigner presigner = new S3PartPresigner(software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                     .endpointOverride(endpoint).region(Region.AP_NORTHEAST_2)
                     .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                     .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                     .build(), endpoint)) {
            client.createBucket(b -> b.bucket("wiki-presign"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-presign");
            long part = 5L * 1024 * 1024;
            long size = part + 100;
            MultipartTarget target = storage.beginMultipart(null);
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            for (int n = 1; n <= 2; n++) {
                long offset = (n - 1) * part;
                long length = n == 1 ? part : size - part;
                PresignedPart url = presigner.presign(target, n, length, java.time.Duration.ofMinutes(5));
                java.net.http.HttpRequest.Builder req = java.net.http.HttpRequest.newBuilder(URI.create(url.url()))
                        .PUT(java.net.http.HttpRequest.BodyPublishers.fromPublisher(
                                java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                                        () -> com.platform.wikibackend.support.SyntheticBytes.slice(21, offset, length)),
                                length));
                url.headers().forEach(req::header);
                java.net.http.HttpResponse<String> res = http.send(
                        req.build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString());
                assertThat(res.statusCode()).as("presigned PUT 응답: " + res.body()).isEqualTo(200);
            }
            List<UploadedPart> parts = storage.listParts(target);
            assertThat(parts).extracting(UploadedPart::partNumber).containsExactly(1, 2);
            assertThat(parts).extracting(UploadedPart::sizeBytes).containsExactly(part, size - part);

            StoredObject stored = storage.completeMultipart(target, parts.stream()
                    .map(p -> new CompletedPart(p.partNumber(), p.etag())).toList());
            assertThat(storage.open(stored.bucket(), stored.key(), stored.version()).contentLength()).isEqualTo(size);
            assertThat(presigner.origin()).isEqualTo(endpoint.toString());
        }
    }

    /** endpoint를 설정하지 않은 AWS S3도 presignOrigin이 나온다 — 엔진 SSRF 허용 목록용(Codex 61 P2). 네트워크 없이 서명만. */
    @Test
    void endpoint_없는_AWS_기본_설정도_서명_URL에서_origin을_얻는다() {
        try (S3PartPresigner presigner = new S3PartPresigner(software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build(), null)) {
            assertThat(presigner.origin()).isNull();
            PresignedPart part = presigner.presign(new MultipartTarget(StorageBackend.S3, "wiki-bucket", "k", "u"), 1, 10,
                    java.time.Duration.ofMinutes(1));
            assertThat(presigner.origin()).startsWith("https://").contains("amazonaws.com");
            assertThat(part.url()).startsWith(presigner.origin() + "/");
        }
    }

    /** 사용자 endpoint + 가상 호스트 방식이면 서명 URL 호스트가 bucket.endpoint라 origin도 거기서 얻는다(Codex 69 P2). */
    @Test
    void 사용자_endpoint_가상_호스트_방식도_서명_URL에서_origin을_얻는다() {
        URI custom = URI.create("http://storage.example.internal:9000");
        try (S3PartPresigner presigner = new S3PartPresigner(software.amazon.awssdk.services.s3.presigner.S3Presigner.builder()
                .endpointOverride(custom).region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(false).build())
                .build(), custom)) {
            PresignedPart part = presigner.presign(new MultipartTarget(StorageBackend.S3, "wiki-bucket", "k", "u"), 1, 10,
                    java.time.Duration.ofMinutes(1));
            assertThat(presigner.origin()).isEqualTo("http://wiki-bucket.storage.example.internal:9000");
            assertThat(part.url()).startsWith(presigner.origin() + "/");
        }
    }

    private static S3Client newClient(URI endpoint) {
        return S3Client.builder()
                .endpointOverride(endpoint)
                .region(Region.AP_NORTHEAST_2)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
    }
}
