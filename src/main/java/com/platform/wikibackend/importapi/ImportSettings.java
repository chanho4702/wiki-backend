package com.platform.wikibackend.importapi;

import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 이관 import 경로 전용 한도(WIKI-2). 사용자 업로드 상한(`WIKI_MAX_ATTACHMENT_MB`, multipart 설정)과는
 * **별개다** — 이관 첨부는 수 GB가 정상이고, 사용자 업로드 상한을 올리면 공개 경로의 방어선이 같이 풀린다(S-35).
 */
@Component
@Getter
public class ImportSettings {

    /** S3 멀티파트 규칙 — 마지막 파트를 뺀 파트는 5MiB 이상, 최대 10,000개. */
    public static final long MIN_PART_SIZE = 5L * 1024 * 1024;
    public static final long MAX_PART_SIZE = 512L * 1024 * 1024;
    public static final int MAX_PARTS = 10_000;

    private final long maxAttachmentBytes;
    private final long rawMaxBytes;
    private final long partSizeBytes;
    private final Duration sessionTtl;
    private final int maxConcurrent;
    private final int retryAfterSeconds;
    private final int revisionKeepCount;

    public ImportSettings(
            @Value("${platform.wiki.import.max-attachment-bytes:53687091200}") long maxAttachmentBytes,
            @Value("${platform.wiki.import.raw-max-bytes:16777216}") long rawMaxBytes,
            @Value("${platform.wiki.import.part-size-bytes:16777216}") long partSizeBytes,
            @Value("${platform.wiki.import.upload.session-ttl:PT72H}") Duration sessionTtl,
            @Value("${platform.wiki.import.max-concurrent:16}") int maxConcurrent,
            @Value("${platform.wiki.import.retry-after-seconds:2}") int retryAfterSeconds,
            @Value("${platform.wiki.revisions.keep-count:100}") int revisionKeepCount) {
        if (maxAttachmentBytes <= 0 || rawMaxBytes <= 0 || maxConcurrent <= 0 || retryAfterSeconds <= 0) {
            throw new IllegalArgumentException("platform.wiki.import.* 한도는 양수여야 합니다");
        }
        if (partSizeBytes < MIN_PART_SIZE || partSizeBytes > MAX_PART_SIZE) {
            throw new IllegalArgumentException("platform.wiki.import.part-size-bytes는 5MiB~512MiB여야 합니다");
        }
        if (sessionTtl.isNegative() || sessionTtl.isZero()) {
            throw new IllegalArgumentException("platform.wiki.import.upload.session-ttl은 양수여야 합니다");
        }
        this.maxAttachmentBytes = maxAttachmentBytes;
        this.rawMaxBytes = rawMaxBytes;
        this.partSizeBytes = partSizeBytes;
        this.sessionTtl = sessionTtl;
        this.maxConcurrent = maxConcurrent;
        this.retryAfterSeconds = retryAfterSeconds;
        this.revisionKeepCount = revisionKeepCount;
    }

    /**
     * 파트 크기 확정 — 제안값(없으면 기본) 이상이면서 10,000파트 안에 들어가게 MiB 단위로 올린다.
     * 50GiB 파일이면 ceil(50GiB/10000) ≈ 5.2MiB라 기본 16MiB가 그대로 쓰인다.
     */
    public long choosePartSize(long sizeBytes, Long requested) {
        long base = requested == null ? partSizeBytes : Math.max(MIN_PART_SIZE, Math.min(requested, MAX_PART_SIZE));
        long needed = (sizeBytes + MAX_PARTS - 1) / MAX_PARTS;
        long size = Math.max(base, needed);
        long mib = 1024L * 1024;
        size = ((size + mib - 1) / mib) * mib;
        if (size > MAX_PART_SIZE) {
            throw new IllegalArgumentException("파일이 너무 커 파트로 나눌 수 없습니다");
        }
        return size;
    }
}
