package com.platform.wikibackend.importapi.upload;

import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.attachment.AttachmentService;
import com.platform.wikibackend.attachment.AttachmentStorageRouter;
import com.platform.wikibackend.attachment.CompletedPart;
import com.platform.wikibackend.attachment.CountingInputStream;
import com.platform.wikibackend.attachment.MultipartTarget;
import com.platform.wikibackend.attachment.StoredObject;
import com.platform.wikibackend.common.IntegrityMismatchException;
import com.platform.wikibackend.common.PayloadTooLargeException;
import com.platform.wikibackend.importapi.ImportAttachments;
import com.platform.wikibackend.importapi.ImportSettings;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.repository.PageRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

/**
 * 이관 대형 첨부 업로드 세션(WIKI-2 W2, 계약 E-2.3) — proxy 모드.
 *
 * 바이트는 요청 스트림 → (파트 지문 + 이어지는 전체 지문) → 저장소 UploadPart/제자리 쓰기로 흐르고 힙에 쌓이지 않는다.
 * DB 트랜잭션은 저장소 I/O를 감싸지 않는다 — 16MB 파트 전송 동안 커넥션을 붙들면 이관이 위키 커넥션 풀을 말린다.
 * 상태 전이(파트 기록·완료·중단)만 짧은 트랜잭션에서 세션 행을 잠그고 한다.
 */
@Service
@Slf4j
public class ImportUploadService {

    public static final String MODE_PROXY = UploadModeResolver.PROXY;
    /** 이 크기 이하는 presigned complete가 요청 안에서 재읽기 검증까지 끝낸다(폴링 없이 200). */
    static final long SYNC_VERIFY_MAX_BYTES = 64L * 1024 * 1024;
    static final String PART_PATH = "/internal/wiki/import/uploads/%s/parts/%d";
    static final int TARGETS_PER_VIEW = 100;
    static final int MAX_TARGETS_PER_REQUEST = 1000;
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<ImportUploadSession.Status> LIVE =
            Set.of(ImportUploadSession.Status.OPEN, ImportUploadSession.Status.VERIFYING);

    private final ImportUploadSessionRepository sessions;
    private final ImportUploadPartRepository parts;
    private final ImportUploadPartLockRepository partLocks;
    private final PageRepository pages;
    private final AttachmentStorageRouter storage;
    private final ImportAttachments registrar;
    private final com.platform.wikibackend.repository.AttachmentRepository attachmentRows;
    private final ImportSettings settings;
    private final RunningDigests digests;
    private final com.platform.wikibackend.importapi.ImportMetrics metrics;
    private final Executor verifier;
    private final UploadModeResolver modes;
    private final java.time.Duration presignTtl;
    /** 파트 쓰기 잠금 연장 간격 — 기한(15분)보다 충분히 짧게. 테스트가 줄인다. */
    java.time.Duration partLockRenew = java.time.Duration.ofSeconds(30);
    private final TransactionTemplate tx;
    private final Clock clock;
    /** 이 노드에서 지금 검증 중인 세션 — 정리 작업이 같은 세션을 겹쳐 돌리지 않게(다른 노드와 겹쳐도 결과는 같다). */
    private final Set<String> verifyingHere = ConcurrentHashMap.newKeySet();

    public ImportUploadService(ImportUploadSessionRepository sessions, ImportUploadPartRepository parts,
                               ImportUploadPartLockRepository partLocks,
                               PageRepository pages, AttachmentStorageRouter storage, ImportAttachments registrar,
                               com.platform.wikibackend.repository.AttachmentRepository attachmentRows,
                               ImportSettings settings, RunningDigests digests,
                               com.platform.wikibackend.importapi.ImportMetrics metrics,
                               @org.springframework.beans.factory.annotation.Qualifier("importUploadVerifier")
                               Executor verifier, UploadModeResolver modes,
                               @org.springframework.beans.factory.annotation.Value(
                                       "${platform.wiki.import.upload.presign-ttl:PT15M}") java.time.Duration presignTtl,
                               PlatformTransactionManager transactions, Optional<Clock> clock) {
        this.sessions = sessions;
        this.parts = parts;
        this.partLocks = partLocks;
        this.pages = pages;
        this.storage = storage;
        this.registrar = registrar;
        this.attachmentRows = attachmentRows;
        this.settings = settings;
        this.digests = digests;
        this.metrics = metrics;
        this.verifier = verifier;
        this.modes = modes;
        this.presignTtl = presignTtl;
        this.tx = new TransactionTemplate(transactions);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock.orElse(Clock.systemUTC());
    }

    /** 세션 열기 결과 — created=false면 기존 세션 재개(또는 업로드 불필요). */
    public record Begun(WikiImportResponses.UploadSession view, boolean created) {
    }

    /** complete 결과 — async=true면 202(VERIFYING, 폴링). */
    public record Completion(WikiImportResponses.UploadSession view, boolean async) {
    }

    // ── 열기 ──

    public Begun begin(long actorId, String importKey, WikiImportRequests.BeginUpload req) {
        long pageId = required(req.pageId(), "pageId");
        if (!pages.existsById(pageId)) throw new NotFoundException("페이지 없음: " + pageId);
        String filename = filename(req.filename());
        long size = required(req.sizeBytes(), "sizeBytes");
        if (size <= 0) throw new IllegalArgumentException("sizeBytes는 1 이상이어야 합니다(빈 파일은 raw 경로를 쓰세요)");
        if (size > settings.getMaxAttachmentBytes()) {
            throw new PayloadTooLargeException("이관 첨부 상한(" + settings.getMaxAttachmentBytes() + "바이트)을 넘습니다");
        }
        String sha = sha256(req.sha256(), "sha256");
        long partSize = settings.choosePartSize(size, req.partSizeBytes());
        int partCount = (int) ((size + partSize - 1) / partSize);
        String mode = chooseMode(req.uploadMode());

        if (importKey != null) {
            Optional<ImportUploadSession> live = sessions.findFirstByImportKeyAndStatusIn(importKey, LIVE);
            if (live.isPresent()) {
                ImportUploadSession s = live.get();
                if (s.getPageId() == pageId && s.getSizeBytes() == size && s.getSha256().equals(sha)) {
                    return new Begun(view(s), false); // 재개 — 엔진이 receivedParts에서 이어 보낸다
                }
                if (s.getStatus() == ImportUploadSession.Status.VERIFYING) {
                    throw new ConflictException("같은 원본의 이전 업로드가 검증 중입니다: " + s.getId());
                }
                abort(s.getId()); // 원본이 바뀌었다(델타) — 옛 세션을 버리고 새로 연다
            }
        }

        Optional<WikiImportResponses.AttachmentRegistered> unchanged =
                registrar.findUnchanged(pageId, filename, importKey, sha);
        if (unchanged.isPresent()) {
            WikiImportResponses.AttachmentRegistered a = unchanged.get();
            return new Begun(new WikiImportResponses.UploadSession(null, pageId, filename, size, sha, partSize,
                    partCount, mode, ImportUploadSession.Status.COMPLETED.name(), List.of(), 0L, null,
                    List.of(), a, null), false);
        }

        MultipartTarget target = storage.beginMultipart(null);
        Instant now = clock.instant();
        ImportUploadSession session = ImportUploadSession.open(pageId, importKey, actorId, filename, size, sha,
                partSize, partCount, target, mode, now, now.plus(settings.getSessionTtl()));
        try {
            tx.executeWithoutResult(status -> sessions.saveAndFlush(session));
        } catch (DataIntegrityViolationException race) {
            // 같은 키로 다른 요청이 방금 열었다(부분 유니크 인덱스). 우리 저장소 업로드는 버리고 그쪽을 재개한다.
            abortQuietly(target);
            // 키 없는 세션은 경합할 유니크 제약이 없다 — 다른 원인(문서가 그 사이 영구 삭제 등)이므로 그대로 올린다.
            // 키 없이 "살아 있는 세션"을 찾으면 다른 문서의 아무 세션이나 돌려주게 된다(Codex 69 P2).
            if (importKey == null) throw race;
            ImportUploadSession winner = sessions.findFirstByImportKeyAndStatusIn(importKey, LIVE)
                    .orElseThrow(() -> race);
            return new Begun(view(winner), false);
        }
        return new Begun(view(session), true);
    }

    // ── 조회 ──

    public WikiImportResponses.UploadSession view(String id) {
        return view(require(id));
    }

    public WikiImportResponses.PartTargets targets(String id, List<Integer> numbers) {
        return targets(id, numbers, null);
    }

    /**
     * 지정한 파트의 대상. mode="proxy"면 presigned 세션이어도 위키 중계 대상을 준다 — 엔진이 presigned URL에 닿지
     * 못할 때의 파트 단위 강등(같은 세션, 같은 저장소 multipart라 섞여도 완료된다).
     */
    public WikiImportResponses.PartTargets targets(String id, List<Integer> numbers, String mode) {
        ImportUploadSession s = require(id);
        if (numbers == null || numbers.isEmpty()) {
            throw new IllegalArgumentException("numbers는 하나 이상이어야 합니다");
        }
        if (numbers.size() > MAX_TARGETS_PER_REQUEST) {
            throw new IllegalArgumentException("한 번에 " + MAX_TARGETS_PER_REQUEST + "개 파트까지 요청할 수 있습니다");
        }
        List<WikiImportResponses.PartTarget> targets = new ArrayList<>();
        if (!s.isOpen()) throw new ConflictException("열린 업로드가 아닙니다(상태 " + s.getStatus() + "): " + id);
        boolean forceProxy = mode != null && UploadModeResolver.PROXY.equalsIgnoreCase(mode.trim());
        touchIfDue(s); // 새 파트 대상을 받아 가는 것 자체가 업로드가 살아 있다는 뜻이다
        for (Integer n : new TreeSet<>(numbers)) {
            requirePartNumber(s, n);
            targets.add(forceProxy ? proxyTarget(s.getId(), n) : target(s, n));
        }
        return new WikiImportResponses.PartTargets(s.getId(), targets);
    }

    // ── 파트 ──

    public WikiImportResponses.PartReceived uploadPart(String id, int partNumber, long contentLength,
                                                       String partSha, InputStream body) {
        ImportUploadSession s = require(id);
        if (!s.isOpen()) throw new ConflictException("열린 업로드가 아닙니다(상태 " + s.getStatus() + "): " + id);
        requirePartNumber(s, partNumber);
        long expected = s.lengthOf(partNumber);
        if (contentLength != expected) {
            throw new IllegalArgumentException("파트 " + partNumber + "의 길이는 " + expected
                    + "바이트여야 합니다(Content-Length " + contentLength + ")");
        }
        String declared = sha256(partSha, "X-Part-Sha256");

        // 같은 파트를 겹쳐 쓰지 않게 먼저 잡는다(Codex 69 P1) — 겹치면 로컬은 바이트가 섞이고, S3는 이긴 ETag와 기록이
        // 어긋나며, 두 요청이 같은 이어 온 지문을 복제해 진 쪽 바이트의 지문을 믿게 된다.
        String token = java.util.UUID.randomUUID().toString();
        if (!acquirePart(id, partNumber, token)) {
            throw new ConflictException("파트 " + partNumber + "을(를) 다른 요청이 쓰는 중입니다 — 잠시 후 다시 보내세요");
        }
        try {
            return writePart(s, partNumber, expected, declared, body, token);
        } finally {
            releasePart(id, partNumber, token);
        }
    }

    private WikiImportResponses.PartReceived writePart(ImportUploadSession s, int partNumber, long expected,
                                                       String declared, InputStream body, String token) {
        String id = s.getId();
        MessageDigest partDigest = RunningDigests.newDigest();
        MessageDigest whole = digests.candidate(id, partNumber);
        if (whole == null) {
            // 차례가 아닌 파트(덮어쓰기·순서 뒤섞임)가 오면 이어 온 전체 지문은 더 이상 저장 내용과 같다고 보장할 수 없다 —
            // 버려서 complete가 저장 객체를 다시 읽게 한다(Codex 61 P1: 덮어쓴 파트를 옛 지문으로 통과시키던 결함).
            digests.forget(id);
        }
        String detected = null;
        String etag;
        long counted;
        try {
            InputStream source = body;
            if (partNumber == 1) {
                byte[] header = body.readNBytes(AttachmentService.SNIFF_HEADER_BYTES);
                detected = AttachmentService.detectContentType(header);
                source = new SequenceInputStream(new ByteArrayInputStream(header), body);
            }
            InputStream digesting = new DigestInputStream(source, partDigest);
            if (whole != null) digesting = new DigestInputStream(digesting, whole);
            // 잠금 연장은 저장소가 바이트를 당기는 사이사이에 한다(Codex 71 P2) — 잃으면 읽기를 끊어 저장소를 더 고치지 않는다.
            LeaseRenewingInputStream leased = new LeaseRenewingInputStream(digesting,
                    () -> renewPart(id, partNumber, token), partLockRenew);
            CountingInputStream in = new CountingInputStream(leased);
            try {
                etag = storage.uploadPart(s.target(), partNumber, s.offsetOf(partNumber), in, expected);
            } catch (com.platform.wikibackend.attachment.MultipartGoneException e) {
                throw gone(id, e);
            } catch (RuntimeException e) {
                if (leased.lost()) throw lostPart(id, partNumber);
                throw e;
            }
            counted = in.count();
            if (counted == expected && body.read() != -1) counted++;
        } catch (IOException e) {
            throw new UncheckedIOException("파트 스트림 읽기 실패", e);
        }
        if (counted != expected) {
            throw new IntegrityMismatchException("파트 " + partNumber + "의 받은 크기(" + counted
                    + "바이트)가 선언(" + expected + "바이트)과 다릅니다");
        }
        String actual = HexFormat.of().formatHex(partDigest.digest());
        if (!actual.equals(declared)) {
            // 기록하지 않는다 — 같은 번호 재전송이 저장소의 파트를 덮어쓴다.
            throw new IntegrityMismatchException("파트 " + partNumber + "의 sha256이 실제 내용과 다릅니다");
        }

        String contentType = detected;
        long received = tx.execute(status -> {
            ImportUploadSession locked = sessions.findByIdForUpdate(id)
                    .orElseThrow(() -> new NotFoundException("업로드 세션 없음: " + id));
            if (!locked.isOpen()) {
                throw new ConflictException("업로드가 그 사이 닫혔습니다(상태 " + locked.getStatus() + "): " + id);
            }
            Instant now = clock.instant();
            ImportUploadPart.Key key = new ImportUploadPart.Key(id, partNumber);
            // 펜싱: 쓰는 사이 잠금 기한이 지나 다른 요청이 가져갔으면 이 기록은 진 쪽이다 — 남기지 않는다.
            if (partLocks.findById(key).filter(l -> l.getToken().equals(token)).isEmpty()) {
                throw lostPart(id, partNumber);
            }
            parts.findById(key).ifPresentOrElse(
                    p -> p.overwrite(expected, actual, etag, now),
                    () -> parts.save(ImportUploadPart.of(id, partNumber, expected, actual, etag, now)));
            if (contentType != null) locked.detectedContentType(contentType); // 파트 1 덮어쓰기면 형식도 바뀐다
            locked.touch(now, now.plus(settings.getSessionTtl()));
            parts.flush();
            return parts.sumBytes(id);
        });
        digests.advance(id, partNumber, whole);
        metrics.part(expected);
        return new WikiImportResponses.PartReceived(id, partNumber, expected, actual, etag, received);
    }

    // ── 완료 ──

    public Completion complete(String id, WikiImportRequests.CompleteUpload req) {
        ImportUploadSession s = require(id);
        switch (s.getStatus()) {
            case COMPLETED -> {
                return new Completion(view(s), false);
            }
            case VERIFYING -> {
                return new Completion(view(s), true);
            }
            case FAILED, ABORTED -> throw new ConflictException(
                    "끝난 업로드는 완료할 수 없습니다(상태 " + s.getStatus() + "): " + id);
            default -> { }
        }
        if (s.isPresigned()) {
            checkPresignedParts(s, req);
        } else {
            checkProxyParts(s, req);
        }

        boolean claimed = Boolean.TRUE.equals(tx.execute(status -> {
            ImportUploadSession locked = sessions.findByIdForUpdate(id).orElseThrow();
            if (!locked.isOpen()) return false;
            locked.verifying(clock.instant(), com.platform.wikibackend.event.IndexingDeferral.active());
            return true;
        }));
        if (!claimed) {
            return complete(id, null); // 다른 요청이 먼저 완료로 넘겼다 — 그 상태를 그대로 보여 준다
        }

        // presigned는 바이트가 위키를 지나지 않았거나(일부만 proxy로 왔을 수 있다) 같은 파트가 덮어쓰였을 수 있어 스트리밍
        // 지문을 믿지 않는다 — 저장 객체를 다시 읽어 검증한다. 작으면 요청 안에서, 크면 비동기(202 → 폴링).
        Optional<String> streamed = s.isPresigned() ? Optional.empty() : digests.finish(id, s.getPartCount());
        if (s.isPresigned()) digests.forget(id);
        if (streamed.isPresent() || s.getSizeBytes() <= SYNC_VERIFY_MAX_BYTES) {
            finish(id, streamed.orElse(null));
            ImportUploadSession after = require(id);
            if (after.getStatus() == ImportUploadSession.Status.FAILED) {
                if (GONE_MESSAGE.equals(after.getFailure())) throw gone(id, null);
                throw new IntegrityMismatchException(after.getFailure());
            }
            if (after.getStatus() == ImportUploadSession.Status.COMPLETED) {
                return new Completion(view(after), false);
            }
            return new Completion(view(after), true); // 저장소 일시 장애 — VERIFYING으로 남고 정리 작업이 민다
        }
        submitVerification(id);
        return new Completion(view(require(id)), true);
    }

    /** proxy 세션: 위키가 기록한 파트가 1..N 전부 있어야 하고, 본문 parts가 오면 지문을 대조한다. */
    private void checkProxyParts(ImportUploadSession s, WikiImportRequests.CompleteUpload req) {
        String id = s.getId();
        List<ImportUploadPart> received = parts.findBySession(id);
        Map<Integer, ImportUploadPart> byNumber = new java.util.HashMap<>();
        received.forEach(p -> byNumber.put(p.partNumber(), p));
        List<Integer> missing = new ArrayList<>();
        for (int n = 1; n <= s.getPartCount(); n++) {
            if (!byNumber.containsKey(n)) missing.add(n);
            if (missing.size() >= 20) break;
        }
        if (!missing.isEmpty()) {
            throw new ConflictException("업로드되지 않은 파트가 있습니다: "
                    + String.join(", ", missing.stream().map(String::valueOf).toList()));
        }
        if (req != null && req.parts() != null) {
            for (WikiImportRequests.CompletedPartRef ref : req.parts()) {
                ImportUploadPart mine = ref.partNumber() == null ? null : byNumber.get(ref.partNumber());
                if (mine == null || ref.sha256() == null || !mine.getSha256().equalsIgnoreCase(ref.sha256())) {
                    throw new IntegrityMismatchException("파트 " + ref.partNumber() + "의 sha256이 위키 기록과 다릅니다");
                }
            }
        }
    }

    /**
     * presigned 세션: 진행의 정본은 저장소 ListParts다(바이트가 위키를 지나지 않았다). 1..N이 전부 있고 각 파트 크기가
     * 계약대로여야 한다. 본문 parts의 etag가 오면 저장소 ETag와 대조한다 — 엔진이 보낸 것과 저장소가 가진 것이 다르면
     * 그 사이 다른 쓰기가 끼어든 것이다. 파트 sha256은 위키가 확인할 수 없으므로 전체 재읽기 검증이 대신한다.
     */
    private void checkPresignedParts(ImportUploadSession s, WikiImportRequests.CompleteUpload req) {
        Map<Integer, com.platform.wikibackend.attachment.UploadedPart> byNumber = new java.util.HashMap<>();
        try {
            storage.listParts(s.target()).forEach(p -> byNumber.put(p.partNumber(), p));
        } catch (com.platform.wikibackend.attachment.MultipartGoneException e) {
            throw gone(s.getId(), e);
        }
        List<Integer> missing = new ArrayList<>();
        for (int n = 1; n <= s.getPartCount(); n++) {
            com.platform.wikibackend.attachment.UploadedPart p = byNumber.get(n);
            if (p == null) {
                missing.add(n);
                if (missing.size() >= 20) break;
            } else if (p.sizeBytes() != s.lengthOf(n)) {
                throw new IntegrityMismatchException("파트 " + n + "의 저장된 크기(" + p.sizeBytes() + "바이트)가 "
                        + s.lengthOf(n) + "바이트가 아닙니다 — 같은 번호로 다시 보내세요");
            }
        }
        if (!missing.isEmpty()) {
            throw new ConflictException("업로드되지 않은 파트가 있습니다: "
                    + String.join(", ", missing.stream().map(String::valueOf).toList()));
        }
        if (req != null && req.parts() != null) {
            for (WikiImportRequests.CompletedPartRef ref : req.parts()) {
                com.platform.wikibackend.attachment.UploadedPart p =
                        ref.partNumber() == null ? null : byNumber.get(ref.partNumber());
                if (p == null || (ref.etag() != null && !unquote(ref.etag()).equals(unquote(p.etag())))) {
                    throw new IntegrityMismatchException("파트 " + ref.partNumber() + "의 ETag가 저장소와 다릅니다");
                }
            }
        }
    }

    private static String unquote(String etag) {
        return etag == null ? "" : etag.replace("\"", "").trim();
    }

    /**
     * VERIFYING 세션을 끝까지 민다: 저장소 확정 → (필요하면) 다시 읽어 지문 계산 → 대조 → 첨부 등록.
     * 정리 작업이 멈춘 VERIFYING을 다시 넣을 때도 이 길을 탄다 — 각 단계가 다시 불려도 같은 결과로 수렴한다.
     *
     * @param knownSha 스트리밍 중에 계산한 전체 지문. null이면 저장 객체를 다시 읽는다.
     */
    void finish(String id, String knownSha) {
        // 검증 임차를 먼저 잡는다(Codex 69 P1) — verifyingHere는 이 노드 안에서만 겹침을 막는다. 여러 노드의 정리 작업이
        // 같은 세션을 동시에 확정·등록하면, 진 쪽 등록 롤백이 이긴 쪽 객체를 지울 수 있었다.
        String token = java.util.UUID.randomUUID().toString();
        if (!claimVerification(id, token)) return;
        ImportUploadSession s = require(id);
        // 색인 보류는 요청 스레드 지역 스위치다 — 검증 풀·정리 작업 스레드에서는 세션에 저장한 값으로 다시 건다(Codex 61 P2).
        boolean enabledHere = s.isDeferIndexing() && !com.platform.wikibackend.event.IndexingDeferral.active();
        if (enabledHere) com.platform.wikibackend.event.IndexingDeferral.enable();
        try {
            finishVerifying(s, knownSha, token);
        } finally {
            if (enabledHere) com.platform.wikibackend.event.IndexingDeferral.clear();
        }
    }

    private void finishVerifying(ImportUploadSession s, String knownSha, String token) {
        String id = s.getId();
        StoredObject stored;
        try {
            stored = completeStorage(s);
        } catch (com.platform.wikibackend.attachment.MultipartGoneException e) {
            log.warn("이관 업로드가 저장소에서 사라졌습니다 — 세션 실패 처리: session={}", id, e);
            markFailedIfOwner(id, token, GONE_MESSAGE);
            return;
        } catch (RuntimeException e) {
            log.error("이관 업로드 저장소 확정 실패(재시도 대상으로 남김): session={}", id, e);
            return; // VERIFYING 그대로 — 정리 작업이 다시 민다
        }
        String actual;
        long size;
        String detected = null;
        try {
            if (knownSha != null) {
                actual = knownSha;
                size = s.getSizeBytes();
            } else {
                Digest d = reread(stored, () -> extendVerification(id, token));
                actual = d.sha256();
                size = d.size();
                detected = d.contentType();
            }
        } catch (RuntimeException e) {
            log.error("이관 업로드 재검증 읽기 실패(재시도 대상으로 남김): session={}", id, e);
            return;
        }
        if (size != s.getSizeBytes() || !actual.equals(s.getSha256())) {
            // 임차를 아직 쥐고 있을 때만 객체를 지운다 — 기한이 지나 다른 노드가 가져갔으면 그쪽이 판단한다.
            if (markFailedIfOwner(id, token, "업로드한 파일의 sha256·크기가 선언과 다릅니다(새 세션으로 다시 보내세요)")) {
                storage.deleteNow(stored);
            }
            return;
        }
        WikiImportResponses.AttachmentRegistered registered;
        try {
            // 형식: proxy는 첫 파트에서 판정해 세션에 있다. presigned는 바이트가 위키를 지나지 않아 재읽기의 앞 64바이트(SNIFF_HEADER_BYTES)로
            // 판정한다(Codex 61 P1: 전부 octet-stream이 되어 이미지·PDF가 인라인 표시에서 거부되던 결함).
            String contentType = s.getContentType() != null ? s.getContentType()
                    : detected != null ? detected : "application/octet-stream";
            // 세션 객체는 이 세션만의 것이지만, 등록 경합에서 진 트랜잭션이 롤백하며 지우면 안 된다(이긴 쪽이 같은 객체를
            // 가리킬 수 있다) — ownsObject=false. 정리는 세션 상태(FAILED·정리 작업)가 맡는다.
            registered = registrar.register(s.getActorId(), s.getPageId(), s.getFilename(), contentType,
                    s.getSizeBytes(), s.getSha256(), stored, s.getImportKey(), false);
        } catch (NotFoundException pageGone) {
            if (markFailedIfOwner(id, token, "대상 페이지가 없습니다: " + s.getPageId())) {
                storage.deleteNow(stored);
            }
            return;
        }
        // 같은 키로 다른 입구(raw·multipart·다른 세션)가 이겼고 그 첨부가 다른 객체를 가리키면, 이 세션의 완성 객체는 아무도
        // 가리키지 않는다 — 지운다(Codex 71 P2). 같은 객체면(이 세션이 등록했거나 다른 검증이 같은 세션 객체를 등록) 남긴다.
        attachmentRows.findById(registered.attachmentId())
                .filter(a -> !stored.key().equals(a.getStorageKey()))
                .ifPresent(a -> storage.deleteNow(stored));
        tx.executeWithoutResult(status -> {
            ImportUploadSession locked = sessions.findByIdForUpdate(id).orElseThrow();
            if (locked.getStatus() == ImportUploadSession.Status.VERIFYING && locked.ownsVerification(token)) {
                locked.completed(registered.attachmentId(), registered.outcome(), clock.instant());
                parts.deleteBySession(id); // 끝난 세션의 파트 행은 쓸모가 없다 — 표를 작게 둔다
            }
        });
    }

    /**
     * 저장소 multipart를 확정한다. 이미 확정된 뒤 다시 불리면(재기동 후 재개) 확정 호출은 실패하지만 객체는
     * 이미 있다 — 그때는 객체를 열어 보고 있으면 확정된 것으로 본다.
     */
    private StoredObject completeStorage(ImportUploadSession s) {
        MultipartTarget target = s.target();
        try {
            List<CompletedPart> completed = s.isPresigned()
                    ? storage.listParts(target).stream()
                            .filter(p -> p.partNumber() <= s.getPartCount())
                            .map(p -> new CompletedPart(p.partNumber(), p.etag())).toList()
                    : parts.findBySession(s.getId()).stream()
                            .map(p -> new CompletedPart(p.partNumber(), p.getEtag())).toList();
            StoredObject done = storage.completeMultipart(target, completed);
            if (done.version() != null) recordCompletedVersion(s.getId(), done.version());
            return done;
        } catch (RuntimeException e) {
            // 이미 확정된 뒤 다시 불린 경우 — 버전 관리 버킷이면 앞선 확정에서 기록한 버전을 쓴다(정확한 버전을 지우기 위해).
            StoredObject guess = new StoredObject(target.backend(), target.bucket(), target.key(), s.getCompletedVersion());
            if (readable(guess)) return guess;
            throw e;
        }
    }

    private boolean readable(StoredObject object) {
        try {
            Resource r = storage.open(object.backend(), object.bucket(), object.key(), object.version());
            if (!r.exists()) return false;
            r.getInputStream().close();
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private record Digest(String sha256, long size, String contentType) {
    }

    /** 재읽기 중 임차 연장 간격 — 임차(30분)보다 충분히 짧게. */
    static final java.time.Duration VERIFY_LEASE = java.time.Duration.ofMinutes(30);
    static final long HEARTBEAT_NANOS = java.time.Duration.ofSeconds(30).toNanos();

    private Digest reread(StoredObject stored, Runnable heartbeat) {
        MessageDigest digest = RunningDigests.newDigest();
        Resource resource = storage.open(stored.backend(), stored.bucket(), stored.key(), stored.version());
        try (InputStream in = new DigestInputStream(resource.getInputStream(), digest)) {
            byte[] header = in.readNBytes(AttachmentService.SNIFF_HEADER_BYTES); // 형식 판정용 — 지문에는 DigestInputStream이 함께 넣는다
            long size = header.length;
            byte[] buffer = new byte[64 * 1024];
            int n;
            long last = System.nanoTime();
            while ((n = in.read(buffer)) > 0) {
                size += n;
                if (System.nanoTime() - last > HEARTBEAT_NANOS) { // 수십 GB 재읽기 동안 임차가 만료되지 않게
                    heartbeat.run();
                    last = System.nanoTime();
                }
            }
            return new Digest(HexFormat.of().formatHex(digest.digest()), size,
                    header.length == 0 ? null : AttachmentService.detectContentType(header));
        } catch (IOException e) {
            throw new UncheckedIOException("업로드 객체 재검증 읽기 실패", e);
        }
    }

    void submitVerification(String id) {
        if (!verifyingHere.add(id)) return;
        try {
            verifier.execute(() -> {
                try {
                    finish(id, null);
                } catch (RuntimeException e) {
                    log.error("이관 업로드 검증 실패: session={}", id, e);
                } finally {
                    verifyingHere.remove(id);
                }
            });
        } catch (RejectedExecutionException full) {
            verifyingHere.remove(id); // 대기열이 찼다 — VERIFYING으로 남고 정리 작업이 나중에 다시 넣는다
            log.warn("이관 업로드 검증 대기열이 찼습니다 — 정리 작업이 다시 시도합니다: session={}", id);
        }
    }

    // ── 중단·정리 ──

    public void abort(String id) {
        ImportUploadSession s = require(id);
        switch (s.getStatus()) {
            case ABORTED -> {
                return;
            }
            case COMPLETED -> throw new ConflictException("완료된 업로드는 중단할 수 없습니다: " + id);
            case VERIFYING -> throw new ConflictException("검증 중인 업로드는 중단할 수 없습니다: " + id);
            default -> { }
        }
        boolean wasOpen = s.isOpen();
        Boolean changed = tx.execute(status -> {
            ImportUploadSession locked = sessions.findByIdForUpdate(id).orElseThrow();
            if (locked.getStatus() != ImportUploadSession.Status.OPEN
                    && locked.getStatus() != ImportUploadSession.Status.FAILED) {
                return false;
            }
            locked.aborted(clock.instant());
            parts.deleteBySession(id);
            return true;
        });
        digests.forget(id);
        if (Boolean.TRUE.equals(changed) && wasOpen) {
            abortQuietly(s.target()); // 행을 먼저 닫는다 — 그 사이 파트가 와도 기록되지 않는다(409)
        }
    }

    /** 정리 작업: 만료된 OPEN 세션을 중단한다. @return 중단한 수 */
    public int abortExpired(int batch) {
        List<String> ids = sessions.findExpiredIds(ImportUploadSession.Status.OPEN, clock.instant(),
                org.springframework.data.domain.PageRequest.of(0, batch));
        int done = 0;
        for (String id : ids) {
            try {
                abort(id);
                done++;
            } catch (RuntimeException e) {
                log.warn("만료 업로드 세션 중단 실패: session={}", id, e);
            }
        }
        return done;
    }

    /** 정리 작업: 오래 멈춘 VERIFYING(노드 재기동 등)을 다시 검증 대기열에 넣는다. @return 넣은 수 */
    public int resumeStaleVerifications(java.time.Duration staleAfter, int batch) {
        List<String> ids = sessions.findStaleIds(ImportUploadSession.Status.VERIFYING,
                clock.instant().minus(staleAfter), org.springframework.data.domain.PageRequest.of(0, batch));
        ids.forEach(this::submitVerification);
        return ids.size();
    }

    // ── 내부 ──

    /** 파트 쓰기 잠금 기한 — 512MiB 파트도 넉넉히 들어가게. 쓰던 노드가 죽으면 이 시간 뒤 다른 요청이 가져간다. */
    static final java.time.Duration PART_LOCK = java.time.Duration.ofMinutes(15);

    private boolean acquirePart(String id, int partNumber, String token) {
        return Boolean.TRUE.equals(tx.execute(status -> {
            // 세션 행 잠금으로 같은 세션의 잠금 획득을 줄 세운다(짧은 트랜잭션 — 바이트 전송은 이 밖에서).
            sessions.findByIdForUpdate(id).orElseThrow(() -> new NotFoundException("업로드 세션 없음: " + id));
            Instant now = clock.instant();
            ImportUploadPart.Key key = new ImportUploadPart.Key(id, partNumber);
            ImportUploadPartLock lock = partLocks.findById(key).orElse(null);
            if (lock != null && lock.heldByOtherAt(token, now)) return false;
            if (lock == null) {
                partLocks.save(ImportUploadPartLock.of(id, partNumber, token, now.plus(PART_LOCK)));
            } else {
                lock.take(token, now.plus(PART_LOCK));
            }
            partLocks.flush();
            return true;
        }));
    }

    /**
     * multipart 확정이 돌려준 객체 버전을 남긴다(Codex 71 P2) — 버전 관리 버킷에서 버전 없이 지우면 삭제 마커만 생기고 데이터
     * 버전은 남는다. 정리(실패·영구 삭제)가 이 버전을 정확히 지운다. 버전 관리가 꺼져 있으면 null이라 기록하지 않는다.
     */
    private void recordCompletedVersion(String id, String version) {
        tx.executeWithoutResult(status -> sessions.findByIdForUpdate(id).ifPresent(l -> l.completedVersion(version)));
    }

    /** 잠금 연장 — 아직 내 토큰이면 기한을 늘린다. @return 내 잠금이면 true */
    private boolean renewPart(String id, int partNumber, String token) {
        return Boolean.TRUE.equals(tx.execute(status -> partLocks.findById(new ImportUploadPart.Key(id, partNumber))
                .filter(l -> l.getToken().equals(token))
                .map(l -> {
                    l.take(token, clock.instant().plus(PART_LOCK));
                    return true;
                })
                .orElse(false)));
    }

    private ConflictException lostPart(String id, int partNumber) {
        digests.forget(id);
        return new ConflictException("파트 " + partNumber + " 쓰기가 다른 요청과 겹쳐 무효가 됐습니다 — 다시 보내세요");
    }

    private void releasePart(String id, int partNumber, String token) {
        try {
            tx.executeWithoutResult(status -> partLocks.release(id, partNumber, token));
        } catch (RuntimeException e) {
            log.warn("파트 잠금 해제 실패(기한이 지나면 풀린다): session={}, part={}", id, partNumber, e);
        }
    }

    /**
     * 저장소가 미완료 업로드를 먼저 지웠을 때의 세션 실패 문구(MinIO stale_uploads_expiry·수명주기 규칙이 위키 TTL보다 짧은
     * 경우). 엔진은 409 또는 status FAILED + 이 문구를 보고 같은 X-Import-Key로 새 세션을 연다(옛 세션은 이미 끝났다).
     */
    static final String GONE_MESSAGE = "저장소가 미완료 업로드를 먼저 정리했습니다(UPLOAD_GONE) — 새 세션으로 다시 보내세요";

    private void markGone(String id) {
        tx.executeWithoutResult(status -> sessions.findByIdForUpdate(id).ifPresent(locked -> {
            if (locked.getStatus() == ImportUploadSession.Status.OPEN
                    || locked.getStatus() == ImportUploadSession.Status.VERIFYING) {
                locked.failed(GONE_MESSAGE, clock.instant());
                parts.deleteBySession(id);
            }
        }));
        digests.forget(id);
    }

    /** 세션을 실패로 닫고 409를 만든다 — 503(일시 장애)으로 내면 엔진이 죽은 세션에 영원히 재시도한다. */
    private ConflictException gone(String id, RuntimeException cause) {
        markGone(id);
        if (cause != null) log.warn("이관 업로드가 저장소에서 사라졌습니다: session={}", id, cause);
        return new ConflictException(GONE_MESSAGE);
    }

    /**
     * presigned 세션의 활동 연장(Codex 69 P2) — 파트 PUT이 위키를 지나지 않아 proxy처럼 파트마다 touch할 수 없다. 저장소에
     * 파트가 보이거나 엔진이 대상을 다시 받아 갈 때 TTL을 늘린다. 매 조회마다 쓰지 않게 5분 이상 줄었을 때만 쓴다.
     */
    private void touchIfDue(ImportUploadSession s) {
        Instant now = clock.instant();
        Instant renewed = now.plus(settings.getSessionTtl());
        if (!s.isOpen() || s.getExpiresAt().isAfter(renewed.minus(java.time.Duration.ofMinutes(5)))) return;
        tx.executeWithoutResult(status -> sessions.findByIdForUpdate(s.getId())
                .filter(ImportUploadSession::isOpen)
                .ifPresent(locked -> locked.touch(now, renewed)));
        s.touch(now, renewed); // 이번 응답의 expiresAt도 새 값으로
    }

    private boolean claimVerification(String id, String token) {
        return Boolean.TRUE.equals(tx.execute(status -> sessions.findByIdForUpdate(id)
                .map(locked -> {
                    Instant now = clock.instant();
                    return locked.claimVerification(token, now, now.plus(VERIFY_LEASE));
                })
                .orElse(false)));
    }

    private void extendVerification(String id, String token) {
        tx.executeWithoutResult(status -> sessions.findByIdForUpdate(id)
                .ifPresent(locked -> locked.extendVerification(token, clock.instant().plus(VERIFY_LEASE))));
    }

    /** 임차를 쥔 채 VERIFYING일 때만 실패로 닫는다. @return 닫았으면 true */
    private boolean markFailedIfOwner(String id, String token, String failure) {
        return Boolean.TRUE.equals(tx.execute(status -> sessions.findByIdForUpdate(id)
                .filter(locked -> locked.getStatus() == ImportUploadSession.Status.VERIFYING
                        && locked.ownsVerification(token))
                .map(locked -> {
                    locked.failed(failure, clock.instant());
                    parts.deleteBySession(id);
                    return true;
                })
                .orElse(false)));
    }

    private void markFailed(String id, String failure) {
        tx.executeWithoutResult(status -> {
            ImportUploadSession locked = sessions.findByIdForUpdate(id).orElseThrow();
            locked.failed(failure, clock.instant());
            parts.deleteBySession(id);
        });
    }

    private void abortQuietly(MultipartTarget target) {
        try {
            storage.abortMultipart(target);
        } catch (RuntimeException e) {
            log.warn("저장소 multipart 중단 실패(수명주기 규칙이 치운다): backend={}, key={}",
                    target.backend(), target.key(), e);
        }
    }

    private ImportUploadSession require(String id) {
        if (id == null || id.length() > 36) throw new NotFoundException("업로드 세션 없음: " + id);
        return sessions.findById(id).orElseThrow(() -> new NotFoundException("업로드 세션 없음: " + id));
    }

    private static void requirePartNumber(ImportUploadSession s, Integer n) {
        if (n == null || n < 1 || n > s.getPartCount()) {
            throw new IllegalArgumentException("파트 번호는 1~" + s.getPartCount() + "이어야 합니다: " + n);
        }
    }

    private WikiImportResponses.UploadSession view(ImportUploadSession s) {
        List<Integer> receivedParts = new ArrayList<>();
        long receivedBytes = 0;
        if (s.isOpen() && s.isPresigned()) {
            // 바이트가 위키를 지나지 않았다 — 저장소가 정본이다(파트 단위 proxy 강등분도 같은 multipart에 있다).
            List<com.platform.wikibackend.attachment.UploadedPart> stored;
            try {
                stored = storage.listParts(s.target());
            } catch (com.platform.wikibackend.attachment.MultipartGoneException e) {
                markGone(s.getId());
                return view(require(s.getId())); // FAILED로 보여 준다 — 엔진은 새 세션을 연다
            }
            if (!stored.isEmpty()) touchIfDue(s); // presigned 파트는 위키를 지나지 않는다 — 진행이 보이면 TTL을 늘린다
            for (com.platform.wikibackend.attachment.UploadedPart p : stored) {
                if (p.partNumber() > s.getPartCount() || p.sizeBytes() != s.lengthOf(p.partNumber())) continue;
                receivedParts.add(p.partNumber());
                receivedBytes += p.sizeBytes();
            }
        } else if (s.getStatus() == ImportUploadSession.Status.OPEN
                || s.getStatus() == ImportUploadSession.Status.VERIFYING) {
            for (ImportUploadPart p : parts.findBySession(s.getId())) {
                receivedParts.add(p.partNumber());
                receivedBytes += p.getSizeBytes();
            }
        } else if (s.getStatus() == ImportUploadSession.Status.COMPLETED) {
            receivedBytes = s.getSizeBytes();
        }
        List<WikiImportResponses.PartTarget> targets = new ArrayList<>();
        if (s.isOpen()) {
            Set<Integer> have = new java.util.HashSet<>(receivedParts);
            for (int n = 1; n <= s.getPartCount() && targets.size() < TARGETS_PER_VIEW; n++) {
                if (!have.contains(n)) targets.add(target(s, n));
            }
        }
        WikiImportResponses.AttachmentRegistered attachment = null;
        if (s.getStatus() == ImportUploadSession.Status.COMPLETED && s.getAttachmentId() != null) {
            attachment = new WikiImportResponses.AttachmentRegistered(s.getAttachmentId(),
                    com.platform.wikibackend.attachment.AttachmentReferences.inlineUrl(s.getAttachmentId()),
                    com.platform.wikibackend.attachment.AttachmentReferences.downloadUrl(s.getAttachmentId()),
                    s.getOutcome(), s.getSizeBytes(), s.getSha256());
        }
        return new WikiImportResponses.UploadSession(s.getId(), s.getPageId(), s.getFilename(), s.getSizeBytes(),
                s.getSha256(), s.getPartSize(), s.getPartCount(), s.getUploadMode(), s.getStatus().name(), receivedParts,
                receivedBytes, s.getExpiresAt(), targets, attachment, s.getFailure());
    }

    private WikiImportResponses.PartTarget target(ImportUploadSession s, int n) {
        if (!s.isPresigned()) return proxyTarget(s.getId(), n);
        com.platform.wikibackend.attachment.S3PartPresigner presigner = modes.presigner();
        if (presigner == null) return proxyTarget(s.getId(), n); // 서명기가 사라졌다(설정 변경) — 중계로
        com.platform.wikibackend.attachment.PresignedPart p = presigner.presign(s.target(), n, s.lengthOf(n), presignTtl);
        return new WikiImportResponses.PartTarget(n, "PUT", p.url(), p.headers(), p.expiresAt());
    }

    private static WikiImportResponses.PartTarget proxyTarget(String id, int n) {
        return new WikiImportResponses.PartTarget(n, "PUT", String.format(PART_PATH, id, n),
                Map.of("Content-Type", "application/octet-stream"), null);
    }

    /**
     * 새 세션의 모드 — 엔진이 proxy를 요청하면 proxy, 아니면 위키 판정(UploadModeResolver). presigned를 요청해도 판정이
     * proxy면 proxy다(응답의 mode가 실제 값).
     */
    private String chooseMode(String requested) {
        if (requested != null && !requested.isBlank()) {
            String r = requested.trim().toLowerCase(java.util.Locale.ROOT);
            if (!r.equals(UploadModeResolver.PROXY) && !r.equals(UploadModeResolver.PRESIGNED)) {
                throw new IllegalArgumentException("uploadMode는 presigned 또는 proxy입니다: " + requested);
            }
            if (r.equals(UploadModeResolver.PROXY)) return UploadModeResolver.PROXY;
        }
        return modes.current().mode();
    }

    /** 첨부 파일명 — 비면 거부, 255자(attachment.filename)를 넘으면 자른다. 경로 구분자는 이름의 일부로 둔다(저장 키는 UUID). */
    public static String filename(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("filename은(는) 필수입니다");
        String name = raw.trim();
        return name.length() > 255 ? name.substring(0, 255) : name;
    }

    public static String sha256(String raw, String field) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(field + "은(는) 필수입니다");
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (!SHA256.matcher(value).matches()) {
            throw new IllegalArgumentException(field + "은(는) sha256 16진수 64자여야 합니다");
        }
        return value;
    }

    private static <T> T required(T value, String field) {
        if (value == null) throw new IllegalArgumentException(field + "은(는) 필수입니다");
        return value;
    }
}
