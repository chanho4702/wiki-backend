package com.platform.wikibackend.page;

import com.platform.wikibackend.collaboration.CollaborationAccessChange;
import com.platform.common.error.ConflictException;
import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.PageType;
import com.platform.wikibackend.event.EventRelay;
import com.platform.wikibackend.event.WikiEvents;
import com.platform.wikibackend.page.dto.PageMoveRequest;
import com.platform.wikibackend.page.dto.PageResponse;
import com.platform.wikibackend.permission.EffectivePermissionService;
import com.platform.wikibackend.permission.MoveImpactException;
import com.platform.wikibackend.permission.WikiAction;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.space.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 트리 이동·재정렬·스페이스 간 이동 — 버전을 올리지 않는 구조 변경. PageService에서 분리(2026-10-18). */
@Service
@RequiredArgsConstructor
@Transactional
public class PageMoveService {

    private final PageRepository pages;
    private final SpaceService spaces;
    private final EffectivePermissionService effective;
    private final EventRelay events;
    private final PageStructure structure;
    private final CollaborationAccessChange collaborationAccess;
    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    /**
     * 트리 이동/재정렬(P1-001) — 부모 변경과 형제 순서를 한 트랜잭션에서 처리한다.
     * 내용 편집이 아니므로 version을 올리지 않고 리비전도 쌓지 않는다(스토어 계약).
     * 스페이스 행을 잠가 같은 스페이스의 동시 재정렬과 직렬화한다.
     */
    public PageResponse move(long userId, long pageId, PageMoveRequest req) {
        Page page = structure.getOwned(pageId);
        spaces.require(userId, page.getSpaceId(), WikiAction.EDIT);
        effective.requireEdit(userId, page);
        PageWriteGuard.requireWritable(page);
        if (page.getType() == PageType.BLOG) {
            throw new IllegalArgumentException("블로그 글은 트리에 속하지 않아 옮길 수 없습니다");
        }
        // W18 이동 영향(설계 §5) — 부모/스페이스가 실제로 바뀔 때, 새 조상의 VIEW 제한이 새로
        // 적용되면 확인 없이는 409. 순수 재정렬(같은 부모)은 영향이 없다.
        long targetSpaceId = req.spaceId() != null ? req.spaceId() : page.getSpaceId();
        boolean relocated = targetSpaceId != page.getSpaceId()
                || !Objects.equals(page.getParentId(), req.parentId());
        // 대상 스페이스·부모를 먼저 인가해야 409 impact가 숨겨진 부모 제목/주체를 누출하지 않는다.
        spaces.require(userId, targetSpaceId, WikiAction.EDIT);
        structure.requireEditableTargetParent(userId, targetSpaceId, req.parentId());
        if (relocated) {
            // 부모 변경은 서브트리 전체의 effective VIEW를 바꾼다. 숨겨진 자손을 대신 옮기지 못하게
            // 실제 변경 대상 전부를 mutation 전에 판정한다.
            List<Page> subtree = structure.collectSubtree(pageId);
            effective.requireEditAll(userId, subtree);
            // 새 조상·스페이스의 권한이 서브트리 전체에 적용된다 — 열린 공동 편집 세션이 다시 확인하게 한다(높음-1).
            collaborationAccess.afterCommit(subtree.stream().map(Page::getId).toList());
        }
        if (relocated && !req.impactConfirmed()) {
            var impact = effective.newViewRestrictionsAfterMove(page, req.parentId());
            if (!impact.isEmpty()) {
                throw new MoveImpactException(impact);
            }
        }
        if (req.spaceId() != null && !Objects.equals(req.spaceId(), page.getSpaceId())) {
            return moveToSpace(userId, pageId, req);
        }
        spaces.lockForReorder(page.getSpaceId());
        Page locked = pages.findByIdForUpdate(pageId)
                .orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
        em.refresh(locked); // getOwned가 올린 엔티티는 FOR UPDATE가 갱신하지 않는다 — 잠근 시점의 부모·순번으로 판단(Codex 75)
        if (!Objects.equals(locked.getParentId(), req.parentId())) {
            structure.validateParent(locked.getSpaceId(), req.parentId(), pageId);
        }
        List<Page> group = siblingsWithout(locked, req.parentId());
        int insertAt = -1;
        if (req.beforeId() != null) {
            for (int i = 0; i < group.size(); i++) {
                if (group.get(i).getId().equals(req.beforeId())) { insertAt = i; break; }
            }
        }
        // beforeId가 그룹에 없으면(드래그 중 stale 참조) 조용히 맨 뒤 — 화면은 이동 후 재조회한다
        if (insertAt < 0) insertAt = group.size();
        place(userId, locked, req.parentId(), group, insertAt);
        return PageResponse.from(locked);
    }

    /** 대상 그룹(새 부모의 형제들)에서 옮기는 문서를 뺀 목록 — 정렬 순서 그대로. */
    private List<Page> siblingsWithout(Page locked, Long parentId) {
        List<Page> group = new ArrayList<>(pages.findSiblings(locked.getSpaceId(), parentId));
        group.removeIf(sibling -> sibling.getId().equals(locked.getId()));
        return group;
    }

    /**
     * 같은 스페이스 안 배치의 공통 꼬리 — 사용자 이동과 이관 이동(moveImported)이 같은 규칙을 탄다. 그룹 안 insertAt 자리에
     * 놓고 1..n으로 다시 매기며, 부모가 바뀌었으면 떠난 그룹을 조밀화하고 색인 이벤트를 낸다. 호출부가 스페이스·행 잠금과
     * 부모 검증(validateParent)을 끝낸 뒤 부른다.
     */
    private void place(long actorId, Page locked, Long parentId, List<Page> group, int insertAt) {
        Long previousParentId = locked.getParentId();
        boolean regrouped = !Objects.equals(previousParentId, parentId);
        locked.rankTo(parentId, locked.getSortOrder());
        group.add(insertAt, locked);
        for (int i = 0; i < group.size(); i++) group.get(i).resequence(i + 1L);
        if (regrouped) {
            structure.resequenceSiblings(locked.getSpaceId(), previousParentId, locked.getId());
            // 부모가 바뀐 사실이 나가지 않으면 색인·활동피드가 스테일해진다(순수 재정렬은 색인 무관)
            events.afterCommit(WikiEvents.pageUpdated(actorId, locked));
        }
    }

    // ── 이관 델타의 문서 이동(WIKI-2, 계약 E-2.11) ──

    /** 결과 — outcome: MOVED(자리를 바꿈) / UNCHANGED(이미 그 부모·그 자리 — 아무것도 하지 않음). position은 0부터. */
    public record ImportedMove(long pageId, Long parentId, int position, long sortOrder, int version, String outcome) {
        public static final String MOVED = "MOVED";
        public static final String UNCHANGED = "UNCHANGED";
    }

    /**
     * 원본에서 위치가 바뀐 이관 문서를 옮긴다(델타). 권한 검사는 없다(import API 원칙 — 엔진이 잡 요청자의 스페이스 ADMIN을
     * 이미 확인했다). 나머지는 사용자 이동과 같은 규칙이다: 같은 스페이스만, 자기 자신·자손 아래 금지(validateParent), 보관 문서·
     * 보관된 부모 거부, 블로그 거부, 스페이스 행 잠금 아래 형제 재정렬, 부모가 바뀌면 공동 편집 세션 권한 재확인과 색인 이벤트.
     *
     * position은 새 부모의 형제 목록(옮기는 문서 제외)에서의 0부터 자리다. null이면 같은 부모일 때 제자리, 다른 부모면 맨 뒤.
     * 목록보다 크면 맨 뒤. 이미 그 부모·그 자리면 UNCHANGED(재전송 멱등). expectedVersion이 현재 버전과 다르면 409 — 이동은
     * 버전을 올리지 않으므로, 그 사이 사람·공동 편집이 본문을 고쳤는지를 엔진이 알 수 있게 한다.
     */
    public ImportedMove moveImported(long actorId, long pageId, Long parentId, Integer position, Long expectedVersion) {
        if (position != null && position < 0) {
            throw new IllegalArgumentException("position은 0 이상이어야 합니다");
        }
        Page page = structure.getOwned(pageId);
        spaces.lockForReorder(page.getSpaceId());
        Page locked = pages.findByIdForUpdate(pageId)
                .orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));
        // 잠근 뒤 다시 읽는다(Codex 75 P1) — getOwned가 이미 영속 컨텍스트에 올린 엔티티는 FOR UPDATE 질의가 갱신하지 않는다.
        // 읽기와 잠금 사이에 커밋된 편집을 못 보면 낡은 버전으로 expectedVersion을 통과시킨다. 검사는 전부 잠근 상태로 한다.
        em.refresh(locked);
        if (expectedVersion != null && expectedVersion.longValue() != locked.getVersion()) {
            throw new ConflictException("다른 사용자가 먼저 수정했습니다 (현재 버전 " + locked.getVersion()
                    + ", 요청 " + expectedVersion + ")");
        }
        if (locked.getType() == PageType.BLOG) {
            throw new IllegalArgumentException("블로그 글은 트리에 속하지 않아 옮길 수 없습니다");
        }
        PageWriteGuard.requireWritable(locked);
        if (parentId != null) {
            Page parent = pages.findById(parentId)
                    .orElseThrow(() -> new NotFoundException("부모 페이지 없음: " + parentId));
            PageWriteGuard.requireWritableParent(parent);
        }
        boolean sameParent = Objects.equals(locked.getParentId(), parentId);
        if (!sameParent) {
            structure.validateParent(locked.getSpaceId(), parentId, pageId); // 다른 스페이스·순환은 400
        }
        // 자리는 트리 형제(블로그 제외)로 센다(Codex 75 P1) — 루트 그룹에는 트리에 안 보이는 블로그 글이 섞여 있어, 전체 목록의
        // 순번으로 세면 [블로그, A, B]에서 B의 자리가 2가 되어 원본 순서와 어긋났다. 실제 배치는 전체 목록 안에서 그 트리 형제
        // 앞에 넣는 것으로 옮긴다.
        List<Page> group = siblingsWithout(locked, parentId);
        List<Page> tree = group.stream().filter(p -> p.getType() != PageType.BLOG).toList();
        int current = -1;
        if (sameParent) {
            List<Page> all = pages.findSiblings(locked.getSpaceId(), parentId).stream()
                    .filter(p -> p.getType() != PageType.BLOG).toList();
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).getId().equals(pageId)) { current = i; break; }
            }
        }
        int target = position == null
                ? (sameParent && current >= 0 ? current : tree.size())
                : Math.min(position, tree.size());
        if (sameParent && current == target) {
            return new ImportedMove(pageId, parentId, current, locked.getSortOrder(), locked.getVersion(),
                    ImportedMove.UNCHANGED);
        }
        if (!sameParent) {
            // 부모가 바뀌면 서브트리의 상속 제한이 바뀐다 — 열린 공동 편집 세션이 권한을 다시 확인하게(사용자 이동과 같다).
            collaborationAccess.afterCommit(structure.collectSubtree(pageId).stream().map(Page::getId).toList());
        }
        int insertAt = target < tree.size() ? group.indexOf(tree.get(target)) : group.size();
        place(actorId, locked, parentId, group, insertAt);
        return new ImportedMove(pageId, parentId, target, locked.getSortOrder(), locked.getVersion(),
                ImportedMove.MOVED);
    }

    /**
     * 스페이스 간 이동 — 양쪽 스페이스 EDIT가 필요하고, 하위 처리는 요청이 정한다
     * (children=with: 서브트리 동반 / promote: 하위는 원래 부모 밑에 남김).
     * 첨부·댓글·리비전은 pageId에 묶여 있어 행 이동이 필요 없고, 검색 색인은 스페이스가
     * 권한 필터라서 이동한 모든 페이지에 pageUpdated를 다시 발행한다.
     */
    private PageResponse moveToSpace(long userId, long pageId, PageMoveRequest req) {
        Long targetSpaceId = req.spaceId();
        spaces.require(userId, targetSpaceId, WikiAction.EDIT);
        // 두 스페이스를 id 순서로 잠근다 — 반대 방향 이동과의 교착 방지
        Page snapshot = structure.getOwned(pageId);
        Long sourceSpaceId = snapshot.getSpaceId();
        long first = Math.min(sourceSpaceId, targetSpaceId);
        long second = Math.max(sourceSpaceId, targetSpaceId);
        spaces.lockForReorder(first);
        spaces.lockForReorder(second);
        Page locked = pages.findByIdForUpdate(pageId)
                .orElseThrow(() -> new NotFoundException("페이지 없음: " + pageId));

        // 대상 부모는 대상 스페이스 소속이어야 한다
        if (req.parentId() != null) {
            Page targetParent = pages.findById(req.parentId())
                    .orElseThrow(() -> new NotFoundException("부모 페이지 없음: " + req.parentId()));
            if (!Objects.equals(targetParent.getSpaceId(), targetSpaceId)) {
                throw new IllegalArgumentException("부모 페이지가 대상 스페이스에 없습니다");
            }
        }

        List<Page> subtree = structure.collectSubtree(pageId);
        if (req.parentId() != null && !req.promoteChildren()
                && subtree.stream().anyMatch(p -> p.getId().equals(req.parentId()))) {
            throw new IllegalArgumentException("페이지를 자신의 하위로 이동할 수 없습니다");
        }

        Long previousParentId = locked.getParentId();
        if (req.promoteChildren()) {
            // 직계 하위를 원래 부모 밑으로 올린다(삭제 PROMOTE와 같은 의미론)
            long nextOrder = pages.findMaxSortOrder(sourceSpaceId, previousParentId);
            for (Page child : pages.findByParentId(pageId)) {
                child.rankTo(previousParentId, ++nextOrder);
                events.afterCommit(WikiEvents.pageUpdated(userId, child));
            }
        } else {
            // 서브트리 동반 — 구조(부모 관계·형제 순서)는 유지하고 spaceId만 바꾼다
            for (Page descendant : subtree) {
                if (descendant.getId().equals(pageId)) continue;
                descendant.moveToSpace(targetSpaceId, descendant.getParentId(), descendant.getSortOrder());
                events.afterCommit(WikiEvents.pageUpdated(userId, descendant));
            }
        }

        long order = pages.findMaxSortOrder(targetSpaceId, req.parentId()) + 1;
        locked.moveToSpace(targetSpaceId, req.parentId(), order);
        structure.resequenceSiblings(sourceSpaceId, previousParentId, pageId);
        events.afterCommit(WikiEvents.pageUpdated(userId, locked));
        return PageResponse.from(locked);
    }
}
