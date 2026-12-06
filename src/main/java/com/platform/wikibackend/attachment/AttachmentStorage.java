package com.platform.wikibackend.attachment;

import org.springframework.core.io.Resource;

import java.io.InputStream;
import java.util.List;

public interface AttachmentStorage {
    StorageBackend backend();

    StoredObject store(InputStream input, long contentLength, String contentType);

    Resource open(String bucket, String key, String version);

    /**
     * 객체의 [start, start+length) 구간만 스트림으로 연다(HTTP Range — 동영상 탐색). 전체를 메모리에 올리지 않고,
     * 앞부분을 읽어 버리지도 않는다(로컬은 파일 위치 이동, S3는 GetObject Range). 범위 검증은 호출부 몫이다.
     */
    InputStream openRange(String bucket, String key, String version, long start, long length);

    boolean delete(String bucket, String key, String version);

    // ── 멀티파트(이관 대형 첨부, WIKI-2 W2) ──
    // 단일 PUT은 S3에서 5GB가 상한이고 중간 실패 시 전부 다시 보내야 한다(S-37). 파트 단위로 받으면
    // 크기 상한이 사라지고 끊긴 곳부터 이어 보낼 수 있다. 바이트는 전부 스트림으로만 지난다.

    /** 업로드를 연다. 완성 전에는 어떤 첨부 행도 이 객체를 가리키지 않는다. */
    MultipartTarget beginMultipart(String contentType);

    /**
     * 파트 하나를 쓴다. 같은 번호를 다시 쓰면 덮어쓴다(재전송 멱등).
     *
     * @param offset 파일 안의 시작 위치(로컬 append가 쓴다 — S3는 번호만 본다)
     * @return 저장소가 준 파트 식별자(S3 ETag, 로컬은 null)
     */
    String uploadPart(MultipartTarget target, int partNumber, long offset, InputStream input, long length);

    /** 파트를 이어 붙여 객체를 확정한다. 파트는 번호 오름차순이어야 한다. */
    StoredObject completeMultipart(MultipartTarget target, List<CompletedPart> parts);

    /**
     * 저장소가 받아 둔 파트 목록(번호 오름차순). presigned 업로드는 바이트가 위키를 지나지 않으므로 이것이 진행의 정본이다.
     * 로컬 저장소는 presigned를 쓰지 않아 지원하지 않는다.
     */
    default java.util.List<UploadedPart> listParts(MultipartTarget target) {
        throw new UnsupportedOperationException(backend() + " 저장소는 파트 목록 조회를 지원하지 않습니다");
    }

    /** 미완료 업로드를 버린다. 이미 없으면 조용히 끝난다(정리 작업이 여러 번 불러도 무해). */
    void abortMultipart(MultipartTarget target);
}
