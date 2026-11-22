package com.platform.wikibackend.importapi.upload;

import com.platform.wikibackend.attachment.AttachmentStorageRouter;
import com.platform.wikibackend.attachment.MultipartTarget;
import com.platform.wikibackend.attachment.PresignedPart;
import com.platform.wikibackend.attachment.S3PartPresigner;
import com.platform.wikibackend.attachment.StorageBackend;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * 이관 업로드 모드 판정(WIKI-2 D-01) — S3면 presigned가 기본, 안 되면 proxy로 **자동 강등**.
 *
 * 설정 `WIKI_IMPORT_UPLOAD_MODE`: `auto`(기본) | `presigned` | `proxy`.
 * - LOCAL 저장소 → proxy(presign 대상이 없다).
 * - `proxy` 설정 → proxy.
 * - `auto`·`presigned` + S3 → **presign 왕복 프로브**: 실제로 multipart를 열고 파트 1번 presigned URL에 1바이트를 PUT해
 *   200이 오는지 본 뒤 업로드를 버린다. 성공하면 presigned, 실패하면 proxy(사유를 storage-info에 노출). `presigned`를
 *   강제해도 프로브가 실패하면 proxy로 내린다 — 서명이 안 맞는 URL을 엔진에 주면 모든 파트가 실패하기 때문이다.
 *
 * 프로브는 **위키에서** 서명 endpoint로의 왕복이다. 엔진 네트워크가 그 endpoint에 닿는지는 위키가 알 수 없으므로 엔진이
 * 세션 열기에서 `uploadMode: "proxy"`를 요청하거나, 파트 단위로 `GET …/parts?numbers=&mode=proxy`로 강등할 수 있다
 * (계약 E-2.3). 결과는 캐시한다(성공 1시간, 실패 5분 — 일시 장애에서 빨리 돌아오게).
 */
@Component
@Slf4j
public class UploadModeResolver {

    public static final String PRESIGNED = "presigned";
    public static final String PROXY = "proxy";

    private final AttachmentStorageRouter storage;
    private final ObjectProvider<S3PartPresigner> presigners;
    private final String configured;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private volatile Decision cached;
    private volatile Instant cachedUntil = Instant.EPOCH;

    /** 판정 결과 — mode는 지금 새 세션에 쓸 기본값, available은 엔진이 고를 수 있는 모드. */
    public record Decision(String mode, List<String> available, String reason, Instant checkedAt) {
    }

    public UploadModeResolver(AttachmentStorageRouter storage, ObjectProvider<S3PartPresigner> presigners,
                              @Value("${platform.wiki.import.upload.mode:auto}") String configured,
                              ObjectProvider<Clock> clock) {
        this.storage = storage;
        this.presigners = presigners;
        this.configured = configured == null ? "auto" : configured.trim().toLowerCase(Locale.ROOT);
        if (!List.of("auto", PRESIGNED, PROXY).contains(this.configured)) {
            throw new IllegalArgumentException("platform.wiki.import.upload.mode는 auto|presigned|proxy입니다: " + configured);
        }
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    public Decision current() {
        Instant now = clock.instant();
        Decision d = cached;
        if (d != null && now.isBefore(cachedUntil)) return d;
        synchronized (this) {
            if (cached != null && now.isBefore(cachedUntil)) return cached;
            Decision fresh = decide(now);
            cached = fresh;
            boolean probeFailed = fresh.reason().startsWith("presign 왕복 실패");
            cachedUntil = now.plus(probeFailed ? Duration.ofMinutes(5) : Duration.ofHours(1));
            if (PROXY.equals(fresh.mode())) {
                log.info("이관 업로드 모드: proxy — {}", fresh.reason());
            } else {
                log.info("이관 업로드 모드: presigned — {}", fresh.reason());
            }
            return fresh;
        }
    }

    /** 테스트·운영 재판정용 — 다음 current()가 다시 프로브한다. */
    public void invalidate() {
        cachedUntil = Instant.EPOCH;
    }

    public S3PartPresigner presigner() {
        return presigners.getIfAvailable();
    }

    private Decision decide(Instant now) {
        if (storage.writeBackend() != StorageBackend.S3) {
            return new Decision(PROXY, List.of(PROXY), "LOCAL 저장소 — presigned 대상이 없다", now);
        }
        if (PROXY.equals(configured)) {
            return new Decision(PROXY, List.of(PROXY), "설정(WIKI_IMPORT_UPLOAD_MODE=proxy)", now);
        }
        S3PartPresigner presigner = presigners.getIfAvailable();
        if (presigner == null) {
            return new Decision(PROXY, List.of(PROXY), "presign 서명기가 없다(S3 설정 비활성)", now);
        }
        String failure = probe(presigner);
        if (failure != null) {
            return new Decision(PROXY, List.of(PROXY), "presign 왕복 실패로 강등: " + failure, now);
        }
        return new Decision(PRESIGNED, List.of(PRESIGNED, PROXY),
                "presign 왕복 성공(" + ("auto".equals(configured) ? "자동" : "설정") + ")", now);
    }

    /** @return 실패 사유, 성공이면 null */
    String probe(S3PartPresigner presigner) {
        MultipartTarget target;
        try {
            target = storage.beginMultipart(null);
        } catch (RuntimeException e) {
            return "multipart 생성 실패(" + e.getClass().getSimpleName() + ")";
        }
        try {
            PresignedPart part = presigner.presign(target, 1, 1, Duration.ofMinutes(1));
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(part.url()))
                    .timeout(Duration.ofSeconds(10))
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{0x2a}));
            part.headers().forEach(request::header);
            HttpResponse<Void> response = http.send(request.build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() / 100 != 2) {
                return "presigned PUT 응답 " + response.statusCode();
            }
            if (storage.listParts(target).stream().noneMatch(p -> p.partNumber() == 1)) {
                return "presigned PUT은 성공했지만 저장소에 파트가 없다";
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "프로브 중단";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + truncate(e.getMessage()));
        } finally {
            try {
                storage.abortMultipart(target);
            } catch (RuntimeException ignored) {
                // 프로브 업로드가 남아도 버킷 수명주기 규칙이 치운다
            }
        }
    }

    private static String truncate(String s) {
        return s.length() > 200 ? s.substring(0, 200) : s;
    }
}
