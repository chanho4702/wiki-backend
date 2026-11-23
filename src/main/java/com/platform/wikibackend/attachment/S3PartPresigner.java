package com.platform.wikibackend.attachment;

import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * presigned UploadPart URL 발급(WIKI-2 W2, D-01) — 파트 하나·짧은 만료. 엔진은 이 URL로 PUT만 하고 S3 자격증명을 갖지 않는다.
 *
 * 서명에 쓰는 endpoint는 **엔진이 닿는 주소**여야 한다. 위키는 내부 endpoint로 저장소에 붙지만 엔진은 다른 네트워크일 수
 * 있어 `WIKI_S3_PRESIGN_ENDPOINT`로 따로 둔다(비면 저장소 endpoint). 서명에는 호스트가 들어가므로 URL을 나중에 고쳐 쓸 수 없다.
 */
public class S3PartPresigner implements AutoCloseable {

    private final S3Presigner presigner;
    private final URI endpoint;

    public S3PartPresigner(S3Presigner presigner, URI endpoint) {
        this.presigner = presigner;
        this.endpoint = endpoint;
    }

    public PresignedPart presign(MultipartTarget target, int partNumber, long contentLength, Duration ttl) {
        PresignedUploadPartRequest presigned = presigner.presignUploadPart(UploadPartPresignRequest.builder()
                .signatureDuration(ttl)
                .uploadPartRequest(UploadPartRequest.builder()
                        .bucket(target.bucket())
                        .key(target.key())
                        .uploadId(target.uploadId())
                        .partNumber(partNumber)
                        .contentLength(contentLength)
                        .build())
                .build());
        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> h : presigned.signedHeaders().entrySet()) {
            String name = h.getKey().toLowerCase(Locale.ROOT);
            // host는 URL이, content-length는 HTTP 클라이언트가 본문 길이로 직접 싣는다(직접 넣으면 대부분의 클라이언트가 거부).
            if (name.equals("host") || name.equals("content-length")) continue;
            headers.put(h.getKey(), String.join(",", h.getValue()));
        }
        // 실제 서명 URL의 origin을 기록한다 — AWS 기본 endpoint뿐 아니라, 사용자 endpoint + 가상 호스트 방식이면
        // 호스트가 bucket.endpoint-host가 되어 설정한 endpoint와 다르다(Codex 69 P2).
        lastOrigin = originOf(URI.create(presigned.url().toString()));
        return new PresignedPart(presigned.url().toString(), headers, presigned.expiration());
    }

    @Override
    public void close() {
        presigner.close();
    }

    /**
     * 엔진이 SSRF 허용 목록에 넣을 origin(scheme://host[:port]). endpoint를 설정하지 않은 AWS S3면 SDK가 정한 서명 URL에서
     * 얻는다(가상 호스트 방식이면 호스트에 버킷 이름이 들어간다 — 허용 목록에 필요한 최소 정보). 아직 서명한 적이 없으면 null
     * (storage-info는 판정 프로브가 먼저 서명하므로 presigned면 값이 있다 — Codex 61 P2).
     */
    public String origin() {
        if (lastOrigin != null) return lastOrigin;
        return endpoint != null ? originOf(endpoint) : null;
    }

    private volatile String lastOrigin;

    private static String originOf(URI uri) {
        int port = uri.getPort();
        return uri.getScheme() + "://" + uri.getHost() + (port > 0 ? ":" + port : "");
    }
}
