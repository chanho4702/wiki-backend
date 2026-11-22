package com.platform.wikibackend.attachment;

import java.time.Instant;
import java.util.Map;

/** 파트 하나에만 유효한 짧은 만료 업로드 URL(presigned UploadPart). headers는 서명에 들어간 것이라 그대로 보내야 한다. */
public record PresignedPart(String url, Map<String, String> headers, Instant expiresAt) {
}
