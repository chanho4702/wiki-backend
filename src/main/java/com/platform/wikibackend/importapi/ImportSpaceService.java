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

    private long count(String jpql, long spaceId) {
        return em.createQuery(jpql, Long.class).setParameter("s", spaceId).getSingleResult();
    }

    private Space requireSpace(long spaceId) {
        return spaces.findById(spaceId).orElseThrow(() -> new NotFoundException("스페이스 없음: " + spaceId));
    }
}
