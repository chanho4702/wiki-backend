package com.platform.wikibackend.attachment;

/**
 * 진행 중인 멀티파트 업로드 하나의 저장소 좌표(이관 업로드 세션, WIKI-2 W2).
 *
 * S3는 bucket·key·uploadId(CreateMultipartUpload가 준 값)이고, 로컬은 key(완성 후 파일명)와
 * uploadId(스테이징 파일 이름)다. 이 좌표는 위키 DB(import_upload_session)에만 남고 엔진에는 나가지 않는다.
 */
public record MultipartTarget(StorageBackend backend, String bucket, String key, String uploadId) {
}
