package com.platform.wikibackend.page;

import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.PageType;
import com.platform.wikibackend.event.EventRelay;
import com.platform.wikibackend.event.WikiEvents;
import com.platform.wikibackend.page.dto.PageResponse;
import com.platform.wikibackend.page.dto.PageRestoreResponse;
import com.platform.wikibackend.page.dto.TrashItem;
import com.platform.wikibackend.permission.EffectivePermissionService;
import com.platform.wikibackend.permission.WikiAction;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.space.SpaceService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 휴지통(W21-1) — 소프트 삭제된 페이지의 목록·복원·영구 삭제.
 *
 * 왜 별도 서비스인가: 여기서만 Page의 @SQLRestriction("deleted_at is null")을 우회한다.
 * 우회 경로를 한 클래스로 몰아두면 "버린 문서가 어디서 되살아날 수 있는가"를 한 곳에서 감사할 수 있다.
 *
 * 권한 정책:
 * - 목록: 스페이스 VIEW + 페이지 제한(effective VIEW)로 행 단위 필터.
 * - 복원: 스페이스 EDIT + 복원되는 모든 페이지에 effective EDIT.
 * - 영구 삭제·비우기: 스페이스 ADMIN + 같은 effective EDIT 전수 검사.
 *   삭제 권한과 영구 삭제 권한을 분리하는 것이 휴지통의 요점이다.
 */
@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class TrashService {

    private final PageRepository pages;
    private final PageDataPurger purger;
    private final SpaceService spaces;
    private final com.platform.wikibackend.audit.AuditService audit;
    private final EffectivePermissionService effective;
    private final EventRelay events;
    private final PageStructure structure;
    private final com.platform.wikibackend.collaboration.CollaborationAccessChange collaborationAccess;

    @Transactional(readOnly = true)
    public List<TrashItem> list(long userId, long spaceId) {
        spaces.getForView(userId, spaceId);
        List<TrashRow> rows = trashRows(spaceId);
        if (rows.isEmpty()) return List.of();

        Map<Long, List<TrashRow>> childrenOf = new HashMap<>();
        for (TrashRow row : rows) {
            childrenOf.computeIfAbsent(row.parentId(), k -> new ArrayList<>()).add(row);
        }
        Set<Long> visible = effective.viewablePageIds(userId, loadForPermission(rows));
        return rows.stream()
                .filter(TrashRow::deletedRoot)
                .filter(row -> visible.contains(row.id()))
                .sorted(Comparator.comparing(TrashRow::deletedAt).reversed())
                .map(row -> new TrashItem(row.id(), row.title(),
                        PageType.from(row.type()), row.icon(),
                        row.deletedAt(), row.deletedBy(),
                        countDescendants(row.id(), childrenOf)))
                .toList();
    }

    /**
     * 복원 — 루트와 함께 버려진 자손을 되살린다. 따로 버려진 하위 묶음(deletedRoot=true)은
     * 그대로 휴지통에 남는다: 사용자가 두 번에 걸쳐 버린 것을 한 번의 복원으로 합치지 않는다.
     */
    public PageRestoreResponse restore(long userId, long pageId) {
        Page root = trashed(pageId);
        spaces.require(userId, root.getSpaceId(), WikiAction.EDIT);

        List<Page> batch = restorableBatch(root);
        effective.requireEditAll(userId, batch);

        // 원래 부모가 사라졌거나(영구 삭제) 아직 휴지통에 있으면 루트로 올린다 —
        // 없는 부모를 그대로 두면 트리 어디에도 나타나지 않는 고아가 된다.
        // 부모가 그사이 다른 스페이스로 옮겨졌거나 보관 중이어도 루트로 올린다(감사 W-08): 스페이스를 넘는
        // 부모-자식은 "서브트리는 한 스페이스 안"이라는 트리·권한·이동의 전제를 깨고, 보관 부모 아래는 자리가 없다.
        Long parentId = root.getParentId();
        Page parent = parentId == null ? null : pages.findById(parentId).orElse(null);
        boolean reparented = parentId != null && (parent == null
                || !java.util.Objects.equals(parent.getSpaceId(), root.getSpaceId())
                || parent.isArchived());
        Long targetParent = reparented ? null : parentId;
        long order = pages.findMaxSortOrder(root.getSpaceId(), targetParent) + 1;

        root.restoreFromTrash(targetParent, order);
        for (Page descendant : batch) {
            if (descendant.getId().equals(root.getId())) continue;
            // 자손은 부모가 함께 살아나므로 원래 자리 그대로 — 순번도 버린 시점 값을 유지한다.
            descendant.restoreFromTrash(descendant.getParentId(), descendant.getSortOrder());
        }
        pages.saveAll(batch);
        // 색인은 삭제 시 pageDeleted로 비워졌다 — 복원한 전부를 다시 올린다.
        batch.forEach(p -> events.afterCommit(WikiEvents.pageUpdated(userId, p)));
        audit.recordPage(userId, com.platform.wikibackend.domain.AuditAction.PAGE_RESTORED, root,
                batch.size() > 1 ? "하위 " + (batch.size() - 1) + "개 함께" : null);
        return new PageRestoreResponse(PageResponse.from(root), reparented, batch.size());
    }

    /** 영구 삭제 — 루트와 함께 버려진 자손을 첨부 객체까지 되돌릴 수 없게 지운다. */
    public void purge(long userId, long pageId) {
        Page root = trashed(pageId);
        spaces.require(userId, root.getSpaceId(), WikiAction.ADMIN);
        List<Page> batch = restorableBatch(root);
        effective.requireEditAll(userId, batch);
        // 지우기 전에 남긴다 — 지운 뒤에는 제목을 읽을 수 없다.
        audit.recordPage(userId, com.platform.wikibackend.domain.AuditAction.PAGE_PURGED, root,
                batch.size() > 1 ? "하위 " + (batch.size() - 1) + "개 함께" : null);
        hardDelete(userId, batch);
    }

    /** 휴지통 비우기 — 사용자가 볼 수 있는 루트 묶음만 지운다. */
    public int empty(long userId, long spaceId) {
        spaces.require(userId, spaceId, WikiAction.ADMIN);
        List<TrashRow> rows = trashRows(spaceId);
        List<Long> rootIds = rows.stream()
                .filter(TrashRow::deletedRoot)
                .map(TrashRow::id)
                .toList();
        int purged = 0;
        Map<Long, List<TrashRow>> childrenOf = childrenIndex(rows); // 스페이스 휴지통은 한 번만 읽는다(W-15)
        for (Long rootId : rootIds) {
            Page root = pages.findAnyById(rootId).orElse(null);
            if (root == null || root.getDeletedAt() == null) continue;
            List<Page> batch = restorableBatch(root, childrenOf);
            effective.requireEditAll(userId, batch);
            audit.recordPage(userId, com.platform.wikibackend.domain.AuditAction.PAGE_PURGED, root,
                    "휴지통 비우기");
            hardDelete(userId, batch);
            purged += batch.size();
        }
        return purged;
    }

    /**
     * 보존 기간 경과분 자동 영구 삭제(스케줄러 전용) — 권한 검사가 없다.
     * 사용자 요청이 아니라 정책 실행이고, 실행 주체가 될 사용자가 없기 때문이다.
     */
    public int purgeExpired(java.time.Instant before) {
        List<Long> expired = pages.findExpiredTrashRootIds(before);
        int purged = 0;
        // 루트마다 스페이스 휴지통 전체를 다시 읽지 않는다 — 스페이스별로 한 번(감사 W-15). 앞 루트를 지운 뒤에도
        // 캐시가 유효한 이유: 묶음은 deletedRoot 경계에서 멈추므로 서로 겹치지 않고, 이미 지워진 루트는
        // 아래 findAnyById에서 걸러진다.
        Map<Long, Map<Long, List<TrashRow>>> childrenBySpace = new HashMap<>();
        for (Long rootId : expired) {
            Page root = pages.findAnyById(rootId).orElse(null);
            if (root == null || root.getDeletedAt() == null) continue;
            List<Page> batch = restorableBatch(root, childrenBySpace.computeIfAbsent(root.getSpaceId(),
                    spaceId -> childrenIndex(trashRows(spaceId))));
            hardDelete(root.getDeletedBy(), batch);
            purged += batch.size();
        }
        if (purged > 0) log.info("휴지통 보존 기간 경과 영구 삭제: {}건", purged);
        return purged;
    }

    /* ── 내부 ────────────────────────────────────────────── */

    private List<TrashRow> trashRows(long spaceId) {
        return pages.findTrashedRows(spaceId).stream().map(TrashRow::from).toList();
    }

    private Page trashed(long pageId) {
        Page p = pages.findAnyById(pageId)
                .orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
        if (p.getDeletedAt() == null) {
            throw new NotFoundException("휴지통에 없는 페이지입니다: " + pageId);
        }
        return p;
    }

    /**
     * 루트와 "루트가 아닌" 버려진 자손. 자손 중 deletedRoot=true인 노드는 그 자신이 별도
     * 휴지통 항목이므로 묶음에서 제외하고, 그 아래도 따라가지 않는다.
     */
    private List<Page> restorableBatch(Page root) {
        return restorableBatch(root, childrenIndex(trashRows(root.getSpaceId())));
    }

    private static Map<Long, List<TrashRow>> childrenIndex(List<TrashRow> rows) {
        Map<Long, List<TrashRow>> childrenOf = new HashMap<>();
        for (TrashRow row : rows) {
            childrenOf.computeIfAbsent(row.parentId(), k -> new ArrayList<>()).add(row);
        }
        return childrenOf;
    }

    private List<Page> restorableBatch(Page root, Map<Long, List<TrashRow>> childrenOf) {
        List<Long> ids = new ArrayList<>();
        Set<Long> visited = new HashSet<>(Set.of(root.getId()));
        Deque<Long> queue = new ArrayDeque<>(List.of(root.getId()));
        while (!queue.isEmpty()) {
            Long cursor = queue.poll();
            for (TrashRow child : childrenOf.getOrDefault(cursor, List.of())) {
                if (child.deletedRoot()) continue; // 따로 버린 묶음 — 경계
                if (!visited.add(child.id())) continue; // 손상 데이터(parent 순환) 방어
                ids.add(child.id());
                queue.add(child.id());
            }
        }
        List<Page> batch = new ArrayList<>();
        batch.add(root);
        if (!ids.isEmpty()) batch.addAll(pages.findAnyByIdIn(ids));
        return batch;
    }

    private int countDescendants(Long rootId, Map<Long, List<TrashRow>> childrenOf) {
        int count = 0;
        Set<Long> visited = new HashSet<>(Set.of(rootId));
        Deque<Long> queue = new ArrayDeque<>(List.of(rootId));
        while (!queue.isEmpty()) {
            for (TrashRow child : childrenOf.getOrDefault(queue.poll(), List.of())) {
                if (child.deletedRoot() || !visited.add(child.id())) continue;
                count++;
                queue.add(child.id());
            }
        }
        return count;
    }

    /** 목록 필터가 쓰는 제한 판정용 엔티티 로드 — 행은 이미 스페이스 스코프다. */
    private List<Page> loadForPermission(List<TrashRow> rows) {
        return pages.findAnyByIdIn(rows.stream().map(TrashRow::id).toList());
    }

    /**
     * 되돌릴 수 없는 삭제 — 딸린 데이터(첨부와 지난 버전 객체, 리비전, 댓글, 리액션, 공동 편집 상태,
     * 작업·라벨·링크·구독·방문·별표·알림)는 {@link PageDataPurger}가 한 번에 지운다(스페이스 삭제와 같은 목록).
     */
    private void hardDelete(Long actorId, List<Page> batch) {
        List<Long> ids = batch.stream().map(Page::getId).toList();
        purger.purgeDependents(ids);
        for (Page p : batch) {
            events.afterCommit(WikiEvents.pageDeleted(
                    actorId == null ? 0L : actorId, p.getId(), p.getSpaceId()));
        }
        // 네이티브 DELETE는 행 수를 기대하지 않아 부모·자식 순서와 FK cascade가 충돌하지 않는다.
        // 서브트리 전체를 IN 하나에 싣지 않는다 — 바인드 파라미터 한도 아래 묶음으로(딸린 데이터와 같은 크기).
        for (int from = 0; from < ids.size(); from += PageDataPurger.CHUNK) {
            pages.deleteAllByIdIncludingTrashed(ids.subList(from, Math.min(ids.size(), from + PageDataPurger.CHUNK)));
        }
    }

    // ── 이관 델타의 원본 삭제 전파(WIKI-2 W6, 계약 E-2.13) ──

    /** 결과 — outcome: TRASHED(이번에 보냄) / ALREADY_TRASHED(이미 휴지통 — 아무것도 하지 않음). */
    public record ImportedTrash(long pageId, String outcome, List<Long> trashedIds, List<Long> promotedIds) {
        public static final String TRASHED = "TRASHED";
        public static final String ALREADY_TRASHED = "ALREADY_TRASHED";
    }

    /**
     * 원본에서 지워진(엔진이 두 번의 전체 스캔과 관리자 승인으로 확정한) 이관 문서를 휴지통으로 보낸다. 복구 가능하고 영구
     * 삭제는 하지 않는다(D-07). 권한 검사·알림은 없고 색인 이벤트(pageDeleted, 올린 자식은 pageUpdated)만 나간다.
     *
     * 사람 문서를 지우는 우회로가 되지 않게: 대상은 import_key가 있는 문서뿐이고, expectedImportKey가 오면 일치해야 한다
     * (엔진 원장의 page id가 그 사이 다른 문서를 가리키게 된 사고를 막는다). 휴지통 행까지 봐야 멱등이 되므로 여기(@SQLRestriction
     * 우회는 TrashService에서만)에 둔다.
     *
     * 하위 문서: 기본은 부모 자리로 올린다(PROMOTE) — 하위가 원본에 살아 있으면 그대로 남아야 하고, 지워졌다면 엔진이 따로
     * 지운다. cascade=true면 함께 휴지통으로 보내되, 사람이 만든(import_key 없는) 하위가 하나라도 있으면 거부(409)한다.
     */
    public ImportedTrash trashImported(long actorId, long pageId, String expectedImportKey, boolean cascade) {
        Page any = pages.findAnyById(pageId).orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
        if (any.getImportKey() == null) {
            throw new ConflictException("이관 문서가 아니라 이관 경로로는 휴지통에 보낼 수 없습니다: " + pageId);
        }
        if (expectedImportKey != null && !expectedImportKey.isBlank()
                && !expectedImportKey.trim().equals(any.getImportKey())) {
            throw new ConflictException("문서의 이관 키가 요청과 다릅니다: " + pageId);
        }
        if (any.getDeletedAt() != null) {
            return new ImportedTrash(pageId, ImportedTrash.ALREADY_TRASHED, List.of(), List.of());
        }
        Page p = pages.findByIdForUpdate(pageId).orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
        List<Long> trashed = new ArrayList<>();
        List<Long> promoted = new ArrayList<>();
        List<Page> children = pages.findByParentId(pageId);
        if (!children.isEmpty()) {
            if (cascade) {
                List<Page> subtree = structure.collectSubtree(pageId).stream()
                        .filter(d -> !d.getId().equals(pageId)).toList();
                if (subtree.stream().anyMatch(d -> d.getImportKey() == null)) {
                    throw new ConflictException(
                            "사람이 만든 하위 문서가 있어 함께 휴지통에 보낼 수 없습니다: " + pageId);
                }
                for (Page d : subtree) {
                    d.moveToTrash(actorId, false);
                    events.afterCommit(WikiEvents.pageDeleted(actorId, d.getId(), d.getSpaceId()));
                    trashed.add(d.getId());
                }
            } else {
                long nextOrder = pages.findMaxSortOrder(p.getSpaceId(), p.getParentId());
                for (Page child : children) {
                    child.rankTo(p.getParentId(), ++nextOrder);
                    events.afterCommit(WikiEvents.pageUpdated(actorId, child));
                    promoted.add(child.getId());
                }
                pages.saveAll(children);
            }
        }
        audit.recordPage(actorId, com.platform.wikibackend.domain.AuditAction.PAGE_TRASHED, p, "import:page.trash");
        p.moveToTrash(actorId, true);
        events.afterCommit(WikiEvents.pageDeleted(actorId, p.getId(), p.getSpaceId()));
        trashed.add(0, pageId);
        // 열린 공동 편집 세션이 권한을 다시 확인하게(일반 삭제와 같다) — 올린 자식은 제한 상속 체인이 바뀌었다.
        List<Long> touched = new ArrayList<>(trashed);
        touched.addAll(promoted);
        collaborationAccess.afterCommit(touched);
        return new ImportedTrash(pageId, ImportedTrash.TRASHED, trashed, promoted);
    }
}
