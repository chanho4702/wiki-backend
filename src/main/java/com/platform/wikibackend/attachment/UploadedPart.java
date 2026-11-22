package com.platform.wikibackend.attachment;

/** 저장소가 실제로 받아 둔 파트 하나(S3 ListParts) — presigned 업로드에서 "어디까지 왔나"의 정본. */
public record UploadedPart(int partNumber, long sizeBytes, String etag) {
}
