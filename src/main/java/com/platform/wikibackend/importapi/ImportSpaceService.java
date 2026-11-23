package com.platform.wikibackend.importapi;

import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.attachment.AttachmentLifecycleStatus;
import com.platform.wikibackend.domain.Attachment;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.event.EventRelay;
import com.platform.wikibackend.event.WikiEvents;
import com.platform.wikibackend.importapi.dto.WikiImportRequests;
import com.platform.wikibackend.importapi.dto.WikiImportResponses;
import com.platform.wikibackend.importapi.upload.ImportUploadSession;
import com.platform.wikibackend.importapi.upload.ImportUploadSessionRepository;
import com.platform.wikibackend.permission.PermissionClient;
import com.platform.wikibackend.repository.SpaceRepository;
import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * 사이트 단위 이관의 스페이스 쪽 창구(WIKI-2 W3, 계약 E-2.8): 키 멱등 생성, 대조 리포트용 집계, 색인 보류 잡의 마감 재색인.
 */
@Service
@Slf4j
public class ImportSpaceService {

    static final int REINDEX_BATCH = 500;
    static final int MAX_KEY = 30;
    static final int MAX_NAME = 100;

    private final SpaceRepository spaces;
    private final PermissionClient permissions;
    private final EventRelay events;
    private final EntityManager em;
    private final ImportUploadSessionRepository uploads;
    private final Executor reindexer;
    private final TransactionTemplate tx;
    private final TransactionTemplate readOnly;

    public ImportSpaceService(SpaceRepository spaces, PermissionClient permissions, EventRelay events,
                              EntityManager em, ImportUploadSessionRepository uploads,
                              @Qualifier("importReindexer") Executor reindexer,
                              PlatformTransactionManager transactions) {
        this.spaces = spaces;
        this.permissions = permissions;
        this.events = events;
        this.em = em;
        this.uploads = uploads;
        this.reindexer = reindexer;
        this.tx = new TransactionTemplate(transactions);
        this.readOnly = new TransactionTemplate(transactions);
        this.readOnly.setReadOnly(true);
        this.readOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 같은 key가 있으면 만들지 않고 돌려준다(EXISTING) — 사람이 만든 스페이스일 수도 있으니 합칠지는 엔진의
     * 매핑 결정이다. 새로 만들면 잡 요청자에게 스페이스 ADMIN을 준다. 부여 실패는 일반 생성과 같이 생성을
     * 되돌리지 않는다(관리자가 권한 화면에서 수습) — 응답의 adminGranted로 알린다.
     */
    public WikiImportResponses.SpaceWritten create(long actorId, WikiImportRequests.CreateSpace req) {
        String key = req.key() == null ? null : req.key().trim();
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("key은(는) 필수입니다");
        if (req.name() == null || req.name().isBlank()) throw new IllegalArgumentException("name은(는) 필수입니다");
        // space.key VARCHAR(30)·name VARCHAR(100) — 넘기면 저장이 실패해 경합으로 오인되고 500이 났다(Codex 61 P2). 엔진이
        // 고쳐 보낼 수 있게 400으로 알린다. (형식 규칙 [a-z0-9-]는 공개 API에만 있다 — 이관은 원본 키를 그대로 쓴다.)
        if (key.length() > MAX_KEY) throw new IllegalArgumentException("key는 " + MAX_KEY + "자 이하여야 합니다: " + key);
        if (req.name().trim().length() > MAX_NAME) {
            throw new IllegalArgumentException("name은 " + MAX_NAME + "자 이하여야 합니다");
        }
        Space existing = spaces.findByKey(key).orElse(null);
        if (existing != null) {
            return new WikiImportResponses.SpaceWritten(existing.getId(), existing.getKey(), existing.getName(),
                    WikiImportResponses.SpaceWritten.EXISTING, false);
        }
        Space saved;
        try {
            saved = tx.execute(status -> {
                Space s = spaces.saveAndFlush(Space.of(key, req.name().trim(), req.description(), actorId));
                events.afterCommit(WikiEvents.spaceCreated(actorId, s));
                return s;
            });
        } catch (DataIntegrityViolationException race) {
            Space winner = spaces.findByKey(key).orElseThrow(() -> race);
            return new WikiImportResponses.SpaceWritten(winner.getId(), winner.getKey(), winner.getName(),
                    WikiImportResponses.SpaceWritten.EXISTING, false);
        }
        boolean granted = permissions.grantSpaceAdmin(actorId, saved.getId());
        return new WikiImportResponses.SpaceWritten(saved.getId(), saved.getKey(), saved.getName(),
                WikiImportResponses.SpaceWritten.CREATED, granted);
    }

    /** 대조 리포트의 "위키 실측" 열. 휴지통 문서(@SQLRestriction)와 거기 딸린 것은 세지 않는다. */
    public WikiImportResponses.SpaceStats stats(long spaceId) {
        return readOnly.execute(status -> {
            requireSpace(spaceId);
            long pagesCount = count("select count(p) from Page p where p.spaceId = :s", spaceId);
            long imported = count("select count(p) from Page p where p.spaceId = :s and p.importKey is not null",
                    spaceId);
            Object[] files = (Object[]) em.createQuery("""
                            select count(a), coalesce(sum(a.sizeBytes), 0) from Attachment a
                             where a.lifecycleStatus = :confirmed
                               and a.pageId in (select p.id from Page p where p.spaceId = :s)
                            """)
                    .setParameter("confirmed", AttachmentLifecycleStatus.CONFIRMED)
                    .setParameter("s", spaceId)
                    .getSingleResult();
            long comments = count("""
                    select count(c) from PageComment c where c.pageId in (select p.id from Page p where p.spaceId = :s)
                    """, spaceId);
            long revisions = count("""
                    select count(r) from PageRevision r where r.pageId in (select p.id from Page p where p.spaceId = :s)
                    """, spaceId);
            long open = uploads.countBySpaceAndStatusIn(spaceId,
                    Set.of(ImportUploadSession.Status.OPEN, ImportUploadSession.Status.VERIFYING));
            return new WikiImportResponses.SpaceStats(spaceId, pagesCount, imported, ((Number) files[0]).longValue(),
                    ((Number) files[1]).longValue(), comments, revisions, open);
        });
    }

    /**
     * 색인 보류 잡의 마감 — 스페이스의 살아 있는 문서·확정 첨부의 색인 이벤트를 다시 발행한다.
     * 요청은 개수만 세고 바로 돌아간다(202). 발행은 전용 스레드가 500건 키셋 배치로 한다 — 이 스레드에는
     * 색인 보류 스위치가 없으므로 이벤트가 나간다.
     */
    public WikiImportResponses.ReindexQueued reindex(long actorId, long spaceId) {
        WikiImportResponses.SpaceStats stats = stats(spaceId);
        reindexer.execute(() -> {
            try {
                long sent = republish(actorId, spaceId);
                log.info("이관 스페이스 재색인 발행 완료: spaceId={}, events={}", spaceId, sent);
            } catch (RuntimeException e) {
                log.error("이관 스페이스 재색인 발행 실패: spaceId={}", spaceId, e);
            }
        });
        return new WikiImportResponses.ReindexQueued(spaceId, stats.pageCount(), stats.attachmentCount(), "QUEUED");
    }

    long republish(long actorId, long spaceId) {
        long sent = 0;
        long after = 0;
        while (true) {
            long cursor = after;
            List<Page> batch = readOnly.execute(status -> em.createQuery(
                            "select p from Page p where p.spaceId = :s and p.id > :after order by p.id", Page.class)
                    .setParameter("s", spaceId).setParameter("after", cursor)
                    .setMaxResults(REINDEX_BATCH).getResultList());
            if (batch == null || batch.isEmpty()) break;
            for (Page p : batch) {
                events.afterCommit(WikiEvents.pageUpdated(actorId, p));
                sent++;
            }
            after = batch.get(batch.size() - 1).getId();
        }
        after = 0;
        while (true) {
            long cursor = after;
            List<Attachment> batch = readOnly.execute(status -> em.createQuery("""
                            select a from Attachment a
                             where a.lifecycleStatus = :confirmed and a.id > :after
                               and a.pageId in (select p.id from Page p where p.spaceId = :s)
                             order by a.id
                            """, Attachment.class)
                    .setParameter("confirmed", AttachmentLifecycleStatus.CONFIRMED)
                    .setParameter("s", spaceId).setParameter("after", cursor)
                    .setMaxResults(REINDEX_BATCH).getResultList());
            if (batch == null || batch.isEmpty()) break;
            for (Attachment a : batch) {
                events.afterCommit(WikiEvents.attachmentAdded(actorId, a, spaceId));
                sent++;
            }
            after = batch.get(batch.size() - 1).getId();
        }
        return sent;
    }

    /** 대조용 키셋 — 스페이스의 살아 있는 이관 문서(import_key 있음). 엔진이 자기 원장(object map)과 맞춰 본다. */
    public WikiImportResponses.ImportedPages importedPages(long spaceId, Long after, Integer limit) {
        int size = keysetLimit(limit);
        return readOnly.execute(status -> {
            requireSpace(spaceId);
            List<Page> rows = em.createQuery("""
                            select p from Page p
                             where p.spaceId = :s and p.importKey is not null and p.id > :after
                             order by p.id
                            """, Page.class)
                    .setParameter("s", spaceId).setParameter("after", after == null ? 0L : after)
                    .setMaxResults(size + 1).getResultList();
            boolean more = rows.size() > size;
            List<Page> page = more ? rows.subList(0, size) : rows;
            return new WikiImportResponses.ImportedPages(page.stream()
                    .map(p -> new WikiImportResponses.ImportedPageItem(p.getId(), p.getImportKey(), p.getParentId(),
                            p.getTitle(), p.getType(), p.getVersion(), p.getUpdatedAt()))
                    .toList(), more ? page.get(page.size() - 1).getId() : null);
        });
    }

    /**
     * 대조용 키셋 — 스페이스의 확정 첨부 중 멱등 원장(import_origin)에 키가 있는 것. 한 첨부에 키가 여럿일 수 있어(원장 행 =
     * 결과 행) 커서는 (첨부 id, 원장 id) 쌍이다 — 첨부 id만 쓰면 같은 첨부의 행이 쪽 경계에 걸칠 때 뒤쪽이 빠졌다(Codex 61 P2).
     */
    public WikiImportResponses.ImportedAttachments importedAttachments(long spaceId, Long after, Long afterOrigin,
                                                                       Integer limit) {
        int size = keysetLimit(limit);
        return readOnly.execute(status -> {
            requireSpace(spaceId);
            List<Object[]> rows = em.createQuery("""
                            select a, o.importKey, o.id from Attachment a, ImportOrigin o
                             where o.kind = :kind and o.targetId = a.id
                               and a.lifecycleStatus = :confirmed
                               and (a.id > :after or (a.id = :after and o.id > :afterOrigin))
                               and a.pageId in (select p.id from Page p where p.spaceId = :s)
                             order by a.id, o.id
                            """, Object[].class)
                    .setParameter("kind", ImportOrigin.Kind.ATTACHMENT)
                    .setParameter("confirmed", AttachmentLifecycleStatus.CONFIRMED)
                    .setParameter("s", spaceId).setParameter("after", after == null ? 0L : after)
                    .setParameter("afterOrigin", afterOrigin == null ? 0L : afterOrigin)
                    .setMaxResults(size + 1).getResultList();
            boolean more = rows.size() > size;
            List<Object[]> page = more ? rows.subList(0, size) : rows;
            List<WikiImportResponses.ImportedAttachmentItem> items = page.stream().map(r -> {
                Attachment a = (Attachment) r[0];
                return new WikiImportResponses.ImportedAttachmentItem(a.getId(), a.getPageId(), (String) r[1],
                        a.getFilename(), a.getSizeBytes(), a.getChecksumSha256());
            }).toList();
            Object[] last = page.isEmpty() ? null : page.get(page.size() - 1);
            return new WikiImportResponses.ImportedAttachments(items,
                    more ? ((Attachment) last[0]).getId() : null,
                    more ? (Long) last[2] : null);
        });
    }

    private static int keysetLimit(Integer limit) {
        int size = limit == null ? 500 : limit;
        if (size < 1 || size > 1000) throw new IllegalArgumentException("limit은 1~1000이어야 합니다");
        return size;
    }

    private long count(String jpql, long spaceId) {
        return em.createQuery(jpql, Long.class).setParameter("s", spaceId).getSingleResult();
    }

    private Space requireSpace(long spaceId) {
        return spaces.findById(spaceId).orElseThrow(() -> new NotFoundException("스페이스 없음: " + spaceId));
    }
}
