package com.platform.wikibackend.attachment;

/**
 * 저장소에 그 멀티파트 업로드가 더 이상 없다(S3 NoSuchUpload, 로컬 스테이징 파일 없음).
 *
 * 저장소 쪽 정리(MinIO stale_uploads_expiry 기본 24h, 버킷 수명주기 규칙)가 위키 세션 TTL보다 먼저 미완료 업로드를 지우면
 * 생긴다. 일시 장애(503)와 구분해야 한다 — 503이면 엔진은 같은 세션으로 영원히 재시도하지만, 이 경우 세션은 되살릴 수 없고
 * 새 세션으로 처음부터 보내야 한다.
 */
public class MultipartGoneException extends RuntimeException {
    public MultipartGoneException(String message, Throwable cause) {
        super(message, cause);
    }
}
