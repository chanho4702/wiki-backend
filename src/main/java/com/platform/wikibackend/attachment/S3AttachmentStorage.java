package com.platform.wikibackend.attachment;

import com.platform.common.error.ServiceUnavailableException;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.ListPartsRequest;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.Part;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.model.UploadPartResponse;

import java.io.InputStream;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

public class S3AttachmentStorage implements AttachmentStorage, AttachmentObjectInventory {

    private final S3Client client;
    private final String bucket;
    private final int listPageSize;

    public S3AttachmentStorage(S3Client client, String bucket) {
        this(client, bucket, 1000);
    }

    /** listPageSize는 테스트가 continuation token 경로를 타려고 줄인다(운영은 S3 최대치 1000). */
    S3AttachmentStorage(S3Client client, String bucket, int listPageSize) {
        this.client = client;
        this.bucket = bucket;
        this.listPageSize = listPageSize;
    }

    @Override
    public String bucket() {
        return bucket;
    }

    /**
     * ListObjectsV2를 continuation token으로 끝까지 넘긴다 — 한 번에 한 페이지만 메모리에 둔다.
     * 버전 관리 버킷이어도 현재 버전만 보인다(이전 버전·삭제 마커는 ListObjectVersions 몫).
     */
    @Override
    public void forEachObject(Predicate<ListedObject> sink) {
        String token = null;
        try {
            do {
                ListObjectsV2Request.Builder request = ListObjectsV2Request.builder()
                        .bucket(bucket).maxKeys(listPageSize);
                if (token != null) request.continuationToken(token);
                ListObjectsV2Response page = client.listObjectsV2(request.build());
                for (S3Object o : page.contents()) {
                    long size = o.size() == null ? 0L : o.size();
                    if (!sink.test(new ListedObject(o.key(), size, o.lastModified()))) return;
                }
                token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
            } while (token != null);
        } catch (SdkException e) {
            throw new ServiceUnavailableException("S3 첨부 목록 조회 실패", e);
        }
    }

    @Override
    public StorageBackend backend() {
        return StorageBackend.S3;
    }

    @Override
    public StoredObject store(InputStream input, long contentLength, String contentType) {
        String key = UUID.randomUUID().toString();
        try {
            PutObjectResponse response = client.putObject(PutObjectRequest.builder()
                    .bucket(bucket)
                    .key(key)
                    .contentType(contentType)
                    .build(), RequestBody.fromInputStream(input, contentLength));
            return new StoredObject(backend(), bucket, key, response.versionId());
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 첨부 저장 실패", e);
        }
    }

    @Override
    public Resource open(String bucket, String key, String version) {
        try {
            GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(requireBucket(bucket)).key(key);
            if (version != null && !version.isBlank()) request.versionId(version);
            ResponseInputStream<GetObjectResponse> input = client.getObject(request.build());
            long contentLength = input.response().contentLength();
            return new InputStreamResource(input) {
                @Override
                public long contentLength() {
                    return contentLength;
                }
            };
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 첨부 조회 실패", e);
        }
    }

    /**
     * GetObject에 Range를 실어 저장소가 그 구간만 보내게 한다 — 앞부분을 받아 버리지 않는다.
     * BoundedInputStream으로 한 번 더 감싸 저장소가 범위를 무시하고 전체를 보내도 응답 길이(Content-Length)를 넘지 않게 한다.
     */
    @Override
    public InputStream openRange(String bucket, String key, String version, long start, long length) {
        try {
            GetObjectRequest.Builder request = GetObjectRequest.builder().bucket(requireBucket(bucket)).key(key)
                    .range("bytes=" + start + "-" + (start + length - 1));
            if (version != null && !version.isBlank()) request.versionId(version);
            return new BoundedInputStream(client.getObject(request.build()), length);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 첨부 조회 실패", e);
        }
    }

    @Override
    public boolean delete(String bucket, String key, String version) {
        try {
            DeleteObjectRequest.Builder request = DeleteObjectRequest.builder().bucket(requireBucket(bucket)).key(key);
            if (version != null && !version.isBlank()) request.versionId(version);
            client.deleteObject(request.build());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── 멀티파트(S-37): CreateMultipartUpload / UploadPart / Complete / Abort ──
    // 미완료 업로드는 abort하지 않으면 저장소에 파트로 남아 용량을 먹는다 — 위키 정리 작업이
    // TTL 지난 세션을 abort하고, 운영에서는 버킷 수명주기 규칙(AbortIncompleteMultipartUpload)을 함께 건다.

    @Override
    public MultipartTarget beginMultipart(String contentType) {
        String key = UUID.randomUUID().toString();
        try {
            CreateMultipartUploadRequest.Builder request = CreateMultipartUploadRequest.builder()
                    .bucket(bucket).key(key);
            if (contentType != null && !contentType.isBlank()) request.contentType(contentType);
            String uploadId = client.createMultipartUpload(request.build()).uploadId();
            return new MultipartTarget(backend(), bucket, key, uploadId);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 멀티파트 업로드 생성 실패", e);
        }
    }

    @Override
    public String uploadPart(MultipartTarget target, int partNumber, long offset, InputStream input, long length) {
        try {
            UploadPartResponse response = client.uploadPart(UploadPartRequest.builder()
                    .bucket(requireBucket(target.bucket()))
                    .key(target.key())
                    .uploadId(target.uploadId())
                    .partNumber(partNumber)
                    .contentLength(length)
                    .build(), RequestBody.fromInputStream(input, length));
            return response.eTag();
        } catch (NoSuchUploadException gone) {
            throw new MultipartGoneException("저장소에 미완료 업로드가 없습니다(정리됨)", gone);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 파트 업로드 실패", e);
        }
    }

    @Override
    public StoredObject completeMultipart(MultipartTarget target, List<CompletedPart> parts) {
        try {
            List<software.amazon.awssdk.services.s3.model.CompletedPart> completed = parts.stream()
                    .map(p -> software.amazon.awssdk.services.s3.model.CompletedPart.builder()
                            .partNumber(p.partNumber()).eTag(p.etag()).build())
                    .toList();
            CompleteMultipartUploadResponse response = client.completeMultipartUpload(
                    CompleteMultipartUploadRequest.builder()
                            .bucket(requireBucket(target.bucket()))
                            .key(target.key())
                            .uploadId(target.uploadId())
                            .multipartUpload(CompletedMultipartUpload.builder().parts(completed).build())
                            .build());
            return new StoredObject(backend(), target.bucket(), target.key(), response.versionId());
        } catch (NoSuchUploadException gone) {
            throw new MultipartGoneException("저장소에 미완료 업로드가 없습니다(정리됐거나 이미 확정됨)", gone);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 멀티파트 업로드 확정 실패", e);
        }
    }

    /** ListParts를 끝까지 넘긴다(한 번에 최대 1000개). 끝난(완료·중단·저장소 정리) 업로드면 {@link MultipartGoneException}. */
    @Override
    public List<UploadedPart> listParts(MultipartTarget target) {
        List<UploadedPart> out = new java.util.ArrayList<>();
        Integer marker = null;
        try {
            while (true) {
                ListPartsRequest.Builder request = ListPartsRequest.builder()
                        .bucket(requireBucket(target.bucket())).key(target.key()).uploadId(target.uploadId())
                        .maxParts(1000);
                if (marker != null) request.partNumberMarker(marker);
                ListPartsResponse page = client.listParts(request.build());
                for (Part p : page.parts()) {
                    out.add(new UploadedPart(p.partNumber(), p.size() == null ? 0L : p.size(), p.eTag()));
                }
                if (!Boolean.TRUE.equals(page.isTruncated()) || page.nextPartNumberMarker() == null) break;
                marker = page.nextPartNumberMarker();
            }
        } catch (NoSuchUploadException gone) {
            throw new MultipartGoneException("저장소에 미완료 업로드가 없습니다(정리됐거나 이미 확정됨)", gone);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 파트 목록 조회 실패", e);
        }
        out.sort(java.util.Comparator.comparingInt(UploadedPart::partNumber));
        return out;
    }

    @Override
    public void abortMultipart(MultipartTarget target) {
        try {
            client.abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(requireBucket(target.bucket()))
                    .key(target.key())
                    .uploadId(target.uploadId())
                    .build());
        } catch (NoSuchUploadException alreadyGone) {
            // 이미 끝났거나 저장소 수명주기 규칙이 먼저 치웠다 — 정리 목적은 달성됐다.
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("S3 멀티파트 업로드 중단 실패", e);
        }
    }

    private String requireBucket(String bucket) {

        if (bucket == null || bucket.isBlank()) {
            throw new IllegalArgumentException("S3 첨부 bucket 메타데이터가 없습니다");
        }
        return bucket;
    }
}
