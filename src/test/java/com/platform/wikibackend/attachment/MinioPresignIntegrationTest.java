package com.platform.wikibackend.attachment;

import com.platform.wikibackend.support.SyntheticBytes;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * presigned 파트 URL이 **서명을 실제로 검사하는** S3 호환 저장소(MinIO)에서 맞는가(WIKI-2 D-01, R-05).
 *
 * s3mock은 서명을 보지 않아 잘못 서명된 URL도 받아 준다 — 거기서만 시험하면 운영 MinIO·사내 S3에서 모든 파트가 403이 나는
 * 사고를 놓친다. 2TB 설치의 사전조건이 실제 S3 호환 저장소(D-14)라 그쪽에서 왕복과 변조 거부를 함께 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
class MinioPresignIntegrationTest {

    private static final String USER = "wikiminio";
    private static final String PASSWORD = "wikiminio-secret";

    /**
     * Docker Hub의 minio/minio는 더 이상 받을 수 없다(2026-11 CI "denied", quay.io도 manifest 없음 — 로컬 캐시로만 녹색이었다).
     * Chainguard가 계속 빌드·배포하는 MinIO 이미지를 digest로 고정한다(서명 검사는 같은 MinIO 서버 코드). 갱신하려면
     * `docker manifest inspect cgr.dev/chainguard/minio:latest`로 받을 수 있는지 먼저 확인한 뒤 digest를 바꾼다.
     * 이미지 사용자가 비루트(65532)라 데이터 경로는 쓰기 가능한 /tmp 아래에 둔다.
     */
    static final String IMAGE =
            "cgr.dev/chainguard/minio@sha256:37919418497f2f8ac6ef5c18760fcd01d1c8f2d17d36723fae0cb2fae67d8093";

    @Container
    static final GenericContainer<?> MINIO = new GenericContainer<>(
            DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("minio/minio"))
            .withEnv("MINIO_ROOT_USER", USER)
            .withEnv("MINIO_ROOT_PASSWORD", PASSWORD)
            .withCommand("server", "/tmp/minio-data")
            .withExposedPorts(9000)
            .waitingFor(Wait.forHttp("/minio/health/live").forPort(9000));

    @Test
    void presigned_파트_왕복이_서명_검사를_통과하고_변조한_URL은_거부된다() throws Exception {
        URI endpoint = URI.create("http://" + MINIO.getHost() + ":" + MINIO.getMappedPort(9000));
        var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(USER, PASSWORD));
        S3Configuration pathStyle = S3Configuration.builder().pathStyleAccessEnabled(true).build();
        try (S3Client client = S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(credentials).serviceConfiguration(pathStyle).build();
             S3PartPresigner presigner = new S3PartPresigner(S3Presigner.builder().endpointOverride(endpoint)
                     .region(Region.US_EAST_1).credentialsProvider(credentials).serviceConfiguration(pathStyle)
                     .build(), endpoint)) {
            client.createBucket(b -> b.bucket("wiki-minio"));
            S3AttachmentStorage storage = new S3AttachmentStorage(client, "wiki-minio");
            long part = 5L * 1024 * 1024;
            long size = part + 321;
            MultipartTarget target = storage.beginMultipart(null);
            HttpClient http = HttpClient.newHttpClient();

            PresignedPart first = presigner.presign(target, 1, part, Duration.ofMinutes(5));
            String tampered = first.url().replace("partNumber=1", "partNumber=2");
            assertThat(put(http, tampered, first, 0, part)).as("변조된 서명 URL").isEqualTo(403);

            assertThat(put(http, first.url(), first, 0, part)).isEqualTo(200);
            PresignedPart second = presigner.presign(target, 2, size - part, Duration.ofMinutes(5));
            assertThat(put(http, second.url(), second, part, size - part)).isEqualTo(200);

            List<UploadedPart> parts = storage.listParts(target);
            assertThat(parts).extracting(UploadedPart::partNumber).containsExactly(1, 2);
            StoredObject stored = storage.completeMultipart(target, parts.stream()
                    .map(p -> new CompletedPart(p.partNumber(), p.etag())).toList());
            assertThat(storage.open(stored.bucket(), stored.key(), stored.version()).contentLength()).isEqualTo(size);
            // 형식은 위키가 바이트로 판정한다 — presigned로 올라간 완성본의 앞 16바이트가 PNG로 판정돼야 한다(Codex 61 P1 경로)
            try (java.io.InputStream in = storage.open(stored.bucket(), stored.key(), stored.version()).getInputStream()) {
                assertThat(AttachmentService.detectContentType(in.readNBytes(16))).isEqualTo("image/png");
            }
        }
    }

    private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};

    private static int put(HttpClient http, String url, PresignedPart signed, long offset, long length) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .PUT(HttpRequest.BodyPublishers.fromPublisher(
                        HttpRequest.BodyPublishers.ofInputStream(() -> offset == 0
                                ? new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(PNG),
                                        SyntheticBytes.slice(8, PNG.length, length - PNG.length))
                                : SyntheticBytes.slice(8, offset, length)), length));
        signed.headers().forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
