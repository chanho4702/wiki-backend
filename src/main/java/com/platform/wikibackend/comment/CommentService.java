package com.platform.wikibackend.comment;

import com.platform.wikibackend.comment.dto.CommentCreateRequest;
import com.platform.wikibackend.comment.dto.CommentResponse;
import com.platform.wikibackend.comment.dto.CommentUpdateRequest;
import com.platform.common.error.ForbiddenException;
import com.platform.common.error.NotFoundException;
import com.platform.wikibackend.domain.Page;
import com.platform.wikibackend.domain.PageComment;
import com.platform.wikibackend.permission.PermissionClient;
import com.platform.wikibackend.permission.WikiAction;
import com.platform.wikibackend.repository.PageCommentRepository;
import com.platform.wikibackend.repository.PageRepository;
import com.platform.wikibackend.space.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * 페이지 댓글/답글. 읽기는 스페이스 VIEW, 작성은 COMMENT(W23) — VIEWER는 남의 댓글을 보되
 * 달지는 못한다. EDITOR·ADMIN은 계층상 COMMENT를 품는다(org-service GrantRole.covers).
 * 수정·삭제는 작성자만, 삭제는 스페이스 ADMIN도 가능하다(moderation).
 */
@Service
@RequiredArgsConstructor
@Transactional
public class CommentService {

    private final PageCommentRepository comments;
    private final PageRepository pages;
    private final SpaceService spaces;
    private final PermissionClient permissions;
    private final com.platform.wikibackend.notification.NotificationService notificationService;
    private final com.platform.wikibackend.permission.EffectivePermissionService effective;
    private final com.platform.wikibackend.watch.WatchService watches;
    private final com.platform.wikibackend.reaction.ReactionService reactions;
    private final com.platform.wikibackend.directory.DisplayNames displayNames;

    @Transactional(readOnly = true)
    public List<CommentResponse> list(long userId, long pageId) {
        Page page = requirePage(pageId);
        spaces.require(userId, page.getSpaceId(), WikiAction.VIEW);
        effective.requireView(userId, page);
        return toResponses(userId, comments.findByPageIdOrderByCreatedAtAscIdAsc(pageId));
    }

    /** 리액션·이름 채우기 — 전량 목록과 쪽 목록이 같은 규칙을 쓴다(둘 다 목록당 조회 1회). */
    private List<CommentResponse> toResponses(long userId, List<PageComment> found) {
        var reactionsById = reactions.forComments(userId, found.stream().map(PageComment::getId).toList());
        // 작성 시점에 토큰 name이 없어 `사용자 #7`로 저장된 옛 댓글만 원장에서 채운다 — 목록당 조회 1회.
        // 진짜 이름이 남아 있는 댓글은 건드리지 않는다: 그때 그 사람의 서명이다.
        java.util.Map<Long, String> names = displayNames.resolve(found.stream()
                .filter(c -> com.platform.wikibackend.directory.DisplayNames
                        .needsFill(c.getAuthorName(), c.getAuthorId()))
                .map(PageComment::getAuthorId)
                .distinct()
                .toList());
        return found.stream()
                .map(c -> CommentResponse.from(c, reactionsById.getOrDefault(c.getId(), List.of()),
                        authorName(c, names)))
                .toList();
    }

    /** 한 쪽 스레드 수 상한. */
    public static final int THREAD_PAGE_MAX = 100;

    /**
     * 스레드 단위 한 쪽(CommentPage 설명 참고). 전량 목록({@link #list})은 기존 호출자를 위해
     * 그대로 둔다 — 그걸 부르는 쪽이 조용히 잘린 목록을 받으면 안 된다.
     *
     * @param kind  "page"(페이지 하단) 또는 "inline"(본문 구간) — 두 화면이 서로 다른 스레드를 그린다
     * @param before 이전 응답의 nextBefore. null이면 최신 스레드부터
     */
    @Transactional(readOnly = true)
    public com.platform.wikibackend.comment.dto.CommentPage listThreads(
            long userId, long pageId, String kind, String before, Integer limit) {
        Page page = requirePage(pageId);
        spaces.require(userId, page.getSpaceId(), WikiAction.VIEW);
        effective.requireView(userId, page);
        String anchorType = anchorTypeOf(kind);
        int size = limit == null ? 20 : Math.max(1, Math.min(limit, THREAD_PAGE_MAX));
        Cursor cursor = Cursor.parse(before);

        List<PageComment> roots = comments.findThreadRoots(pageId, anchorType, cursor == null,
                cursor == null ? Instant.EPOCH : cursor.at(), cursor == null ? 0L : cursor.id(),
                org.springframework.data.domain.Limit.of(size + 1));
        boolean more = roots.size() > size;
        if (more) roots = roots.subList(0, size);
        String next = more ? Cursor.of(roots.get(roots.size() - 1)) : null;

        List<PageComment> found = new java.util.ArrayList<>(roots);
        if (!roots.isEmpty()) {
            found.addAll(comments.findByParentIdInOrderByCreatedAtAscIdAsc(
                    roots.stream().map(PageComment::getId).toList()));
        }
        long threads = comments.countByPageIdAndParentIdIsNullAndAnchorType(pageId, anchorType);
        long replies = comments.countRepliesOfKind(pageId, anchorType);
        return new com.platform.wikibackend.comment.dto.CommentPage(
                toResponses(userId, found), next, threads, threads + replies);
    }

    private static String anchorTypeOf(String kind) {
        if (kind == null || kind.isBlank() || "page".equalsIgnoreCase(kind)) return "PAGE";
        if ("inline".equalsIgnoreCase(kind)) return "INLINE";
        throw new IllegalArgumentException("댓글 종류는 page 또는 inline이어야 합니다: " + kind);
    }

    /**
     * 키셋 커서 — "작성 시각(초.나노)~id". 시각과 id를 함께 싣는 이유는 findThreadRoots 주석 참고.
     * 화면에는 불투명한 문자열이고, 형식이 깨졌으면 400이다(첫 쪽으로 조용히 되돌리지 않는다).
     */
    private record Cursor(Instant at, long id) {
        static String of(PageComment c) {
            Instant at = c.getCreatedAt();
            return at.getEpochSecond() + "." + at.getNano() + "~" + c.getId();
        }

        static Cursor parse(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                int tilde = raw.indexOf('~');
                int dot = raw.indexOf('.');
                if (tilde < 0 || dot < 0 || dot > tilde) throw new IllegalArgumentException();
                long seconds = Long.parseLong(raw.substring(0, dot));
                long nanos = Long.parseLong(raw.substring(dot + 1, tilde));
                return new Cursor(Instant.ofEpochSecond(seconds, nanos), Long.parseLong(raw.substring(tilde + 1)));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("댓글 목록 커서가 올바르지 않습니다: " + raw);
            }
        }
    }

    public CommentResponse create(long userId, String userName, long pageId, CommentCreateRequest req) {
        Page page = requirePage(pageId);
        // 작성은 COMMENT(W23) — 보는 사람 모두가 댓글을 달 수 있으면 안 되는 스페이스가 있다.
        // 읽기는 여전히 VIEW: 댓글을 못 다는 사람도 남들의 댓글은 본다(컨플루언스와 같다).
        spaces.require(userId, page.getSpaceId(), WikiAction.COMMENT);
        effective.requireView(userId, page);
        if (req.parentId() != null) {
            PageComment parent = comments.findById(req.parentId())
                    .orElseThrow(() -> new NotFoundException("부모 코멘트를 찾을 수 없습니다: " + req.parentId()));
            if (!parent.getPageId().equals(pageId)) {
                throw new IllegalArgumentException("부모 코멘트가 같은 페이지에 없습니다");
            }
            if (parent.getParentId() != null) {
                throw new IllegalArgumentException("답글에는 답글을 달 수 없습니다");
            }
        }
        String author = normalizeAuthorName(userName, userId);
        String body = req.body().trim();
        PageComment saved;
        if (req.anchorQuote() != null && !req.anchorQuote().isBlank()) {
            if (req.parentId() != null) {
                throw new IllegalArgumentException("답글에는 본문 구간을 붙일 수 없습니다");
            }
            // 앵커는 **렌더된 본문** 기준이다(사용자가 화면에서 드래그한 텍스트).
            // 마크다운 원문과 대조하지 않는 이유: 서식을 가로지르는 선택(`배포는 **금요일**에`)은
            // 원문에 그대로 없어서 정당한 선택을 거부하게 된다. 서버는 앵커를 보관만 하고,
            // 실제 위치 찾기는 렌더러가 한다 — 못 찾으면 "위치 없음"으로 남긴다.
            int occurrence = req.anchorOccurrence() == null ? 0 : req.anchorOccurrence();
            if (occurrence < 0) {
                throw new IllegalArgumentException("본문 구간 위치가 올바르지 않습니다");
            }
            saved = comments.save(PageComment.inlineOf(
                    pageId, userId, author, body, req.anchorQuote(), occurrence));
        } else {
            saved = comments.save(PageComment.of(pageId, req.parentId(), userId, author, body));
        }
        // 댓글을 달면 그 문서의 대화에 참여한 것이다 — 컨플루언스와 같이 자동 구독한다.
        watches.autoWatch(pageId, userId);
        notificationService.onCommentAdded(userId, page, saved.getBody());
        return CommentResponse.from(saved);
    }

    /**
     * 이관 전용 내부 경로(W29 M3 §5.2) — 원본 댓글을 그대로 옮겨 적는다.
     *
     * {@link #create}를 부르지 않는 이유는 {@code ImportedPageWriter}와 같다.
     * 1. **알림을 쏘지 않는다** — 댓글 3000건을 옮기면 구독자에게 3000통이 간다. 이관은
     *    "새 댓글이 달렸다"는 사건이 아니라 데이터 이전이다.
     * 2. **자동 구독하지 않는다** — 이관 담당자가 옮긴 문서 전부의 대화를 구독하게 되면 안 된다.
     * 3. **권한을 다시 묻지 않는다** — 잡 요청자는 이미 대상 스페이스 ADMIN이고, 문서 제한은
     *    같은 RESOLVE에서 방금 적용된 것이라 여기서 되물으면 자기가 건 자물쇠에 자기가 걸린다.
     * 4. **시각을 원본 것으로 되돌린다** — 저장 뒤 created_at을 한 번 더 눌러야 한다.
     *
     * 작성자 id는 잡 요청자이고 이름은 원본 표시 이름이다(기획 P2) — 계정을 새로 만들지 않는 것이
     * 이 모듈의 전제이고, 이름 스냅샷 컬럼이 이미 그 자리를 갖고 있다.
     *
     * @return 만들어진 댓글 id
     */
    // REQUIRED(클래스 기본): import API가 댓글과 멱등 원장(import_origin)을 한 트랜잭션에 묶는다(WIKI-2) —
    // 여기서 따로 커밋하면 원장 경합으로 롤백돼도 댓글만 남아 같은 원본 댓글이 두 벌이 된다.
    public long createImported(long pageId, Long parentId, long authorId, String authorName,
                               String body, Instant createdAt) {
        PageComment saved = comments.saveAndFlush(PageComment.imported(pageId, parentId, authorId,
                normalizeAuthorName(authorName, authorId), body, createdAt));
        if (createdAt != null) {
            comments.overwriteCreatedAt(saved.getId(), createdAt);
        }
        return saved.getId();
    }

    /** 해결/재개 — 인라인 스레드만 대상이고, VIEW 권한이 있으면 누구나 닫을 수 있다(컨플루언스 규칙). */
    public CommentResponse setResolved(long userId, long commentId, boolean resolved) {
        PageComment comment = requireComment(commentId);
        Page page = requirePage(comment.getPageId());
        spaces.require(userId, page.getSpaceId(), WikiAction.VIEW);
        effective.requireView(userId, page);
        if (!comment.isInline()) {
            throw new IllegalArgumentException("인라인 댓글만 해결할 수 있습니다");
        }
        if (resolved) comment.resolve(userId, Instant.now());
        else comment.reopen();
        return CommentResponse.from(comment);
    }


    public CommentResponse update(long userId, long commentId, CommentUpdateRequest req) {
        PageComment comment = requireComment(commentId);
        Page page = requirePage(comment.getPageId());
        spaces.require(userId, page.getSpaceId(), WikiAction.VIEW);
        effective.requireView(userId, page);
        if (!comment.getAuthorId().equals(userId)) {
            throw new ForbiddenException("본인의 코멘트만 수정할 수 있습니다");
        }
        String trimmed = req.body().trim();
        if (!trimmed.equals(comment.getBody())) {
            comment.edit(trimmed, Instant.now());
        }
        return CommentResponse.from(comment);
    }

    /** 최상위 댓글을 지우면 답글도 함께 사라진다(FK cascade). */
    public void delete(long userId, long commentId) {
        PageComment comment = requireComment(commentId);
        Page page = requirePage(comment.getPageId());
        spaces.require(userId, page.getSpaceId(), WikiAction.VIEW);
        effective.requireView(userId, page);
        boolean isAuthor = comment.getAuthorId().equals(userId);
        if (!isAuthor) {
            com.platform.wikibackend.permission.PermissionDecision decision =
                    permissions.check(userId, page.getSpaceId(), WikiAction.ADMIN);
            if (!decision.allowed()) {
                String message = decision.accountMessage();
                throw new ForbiddenException(message == null ? "본인의 코멘트만 삭제할 수 있습니다" : message);
            }
        }
        // 리액션은 FK 없이 (type, id)로만 매달려 있다 — 지우기 전에 답글 것까지 걷어낸다.
        // 페이지의 댓글 전량이 아니라 이 댓글과 그 답글만 읽는다.
        reactions.removeAllForComment(commentId);
        for (PageComment reply : comments.findByParentIdOrderByCreatedAtAscIdAsc(commentId)) {
            reactions.removeAllForComment(reply.getId());
        }
        // bulk 한 방 — 개별 delete는 PG의 답글 cascade와 충돌하고, H2에는 cascade가 없다.
        comments.deleteWithReplies(commentId);
    }

    private Page requirePage(long pageId) {
        return pages.findById(pageId)
                .orElseThrow(() -> new NotFoundException("페이지를 찾을 수 없습니다: " + pageId));
    }

    private PageComment requireComment(long commentId) {
        return comments.findById(commentId)
                .orElseThrow(() -> new NotFoundException("코멘트를 찾을 수 없습니다: " + commentId));
    }

    /** 폴백 자리에만 원장 이름을 넣는다 — 못 찾으면 저장된 `사용자 #N`이 그대로 나간다 */
    private static String authorName(PageComment comment, java.util.Map<Long, String> names) {
        String stored = comment.getAuthorName();
        if (!com.platform.wikibackend.directory.DisplayNames.needsFill(stored, comment.getAuthorId())) return stored;
        return names.getOrDefault(comment.getAuthorId(), stored);
    }

    private static String normalizeAuthorName(String userName, long userId) {
        if (userName == null || userName.isBlank()) return "사용자 #" + userId;
        String trimmed = userName.trim();
        return trimmed.length() <= 120 ? trimmed : trimmed.substring(0, 120);
    }
}
