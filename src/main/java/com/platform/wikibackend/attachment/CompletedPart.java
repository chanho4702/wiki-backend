package com.platform.wikibackend.attachment;

/** complete에 넘기는 파트 하나 — S3는 UploadPart가 돌려준 ETag가 필요하다(로컬은 쓰지 않는다). */
public record CompletedPart(int partNumber, String etag) {
}
