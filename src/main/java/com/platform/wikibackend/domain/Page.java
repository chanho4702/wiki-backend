package com.platform.wikibackend.domain;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.SQLRestriction;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;

@Entity
@Table(name = "page")
/*
 * 휴지통(V13) — 버려진 페이지는 모든 JPQL·파생 쿼리에서 자동으로 빠진다.
 * 조회 경로마다 `deleted_at is null`을 손으로 붙이는 방식은 한 군데만 빠뜨려도 버린 문서가
 * 트리·검색·첨부 어딘가에서 되살아나므로 쓰지 않는다. 휴지통 자신을 읽어야 하는 경로는
 * PageRepository의 네이티브 쿼리(findAnyById / findTrashedRows)로만 우회한다.
 */
@SQLRestriction("deleted_at is null")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Page {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // updatable: 스페이스 간 이동(moveToSpace)이 이 컬럼을 갱신한다 — 예전 updatable=false는
    // 이동 시 dirty checking이 spaceId 변경을 조용히 버리는 함정이었다.
    @Column(name = "space_id", nullable = false)
    private Long spaceId;

    @Column(name = "parent_id")
    private Long parentId; // NULL = 루트

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PageType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private PageStatus status;

    @Column(nullable = false)
    private String title;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    /** 형제(같은 스페이스·같은 부모) 안의 정렬 순번 — move가 1..n으로 조밀하게 유지한다(V9). */
    @Column(name = "sort_order", nullable = false)
    private Long sortOrder;

    /** 이모지 아이콘(V10) — NULL = 기본 문서 아이콘. 트리·제목 옆 표시용 메타데이터. */
    @Column(length = 16)
    private String icon;

    /** 누적 조회수(V10) — 증가는 리포지토리의 원자 UPDATE로만 한다(동시 조회 lost update 방지). */
    @Column(name = "view_count", nullable = false)
    private Long viewCount;

    @Column(nullable = false)
    private Integer version; // 낙관적 잠금 겸 현재 버전 번호 — 수동 관리(@Version 아님)

    @Column(name = "created_by", nullable = false, updatable = false)
    private Long createdBy;

    @Column(name = "updated_by", nullable = false)
    private Long updatedBy;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private Instant updatedAt;

    /** 휴지통(V13) — NULL이면 살아 있는 페이지. 값이 있으면 @SQLRestriction이 조회에서 뺀다. */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "deleted_by")
    private Long deletedBy;

    /** 사용자가 직접 버린 페이지만 true — cascade로 딸려간 자손은 false(복원 묶음의 경계). */
    @Column(name = "deleted_root", nullable = false)
    private boolean deletedRoot;

    /**
     * 보관(V25) — 값이 있으면 트리·검색에서 빠지되 링크로는 계속 열린다. 휴지통과 달리
     * @SQLRestriction에 걸지 않는다: 보관은 "숨김"이지 "삭제"가 아니다.
     */
    @Column(name = "archived_at")
    private Instant archivedAt;

    @Column(name = "archived_by")
    private Long archivedBy;

    @Column(name = "archived_root", nullable = false)
    private boolean archivedRoot;

    /**
     * 문서 소유자(V33) — 기본 책임자 표시일 뿐 권한과 무관하다. 기본값 없음(created_by를 복사하지
     * 않는다): "아무도 정하지 않았다"와 "만든 사람이 담당이다"는 다른 사실이다.
     */
    @Column(name = "owner_id")
    private Long ownerId;

    /** 검증(V33) — 사람이 "읽어봤고 맞다"를 누른 시각·주체·유효기간. 만료 판정은 읽는 쪽이 한다. */
    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "verified_by")
    private Long verifiedBy;

    @Column(name = "verified_until")
    private Instant verifiedUntil;

    /**
     * 이관 원본의 작성자 이름(V36) — 우리 계정으로 **대조하지 못했을 때만** 값이 있다.
     * created_by를 덮어쓰지 않는 이유: 그 컬럼은 "우리 쪽에서 누구 책임인가"이고, 그건 이관
     * 담당자가 맞다. 화면은 이 값이 있으면 작성자 자리에 "이관됨 · {원본 이름}"을 보여준다.
     */
    @Column(name = "imported_author_name", length = 255)
    private String importedAuthorName;

    /** 원본 문서 주소(V36) — 이름만으로는 누구인지 확인할 길이 없어 원본으로 가는 길을 함께 남긴다. */
    @Column(name = "imported_source_url", length = 1024)
    private String importedSourceUrl;

    /**
     * 이관 멱등 키(V38) — 이관으로 들어온 문서에만 값이 있다. 엔진이 정하는 불투명한 문자열이고
     * (예: `confluence-dc:{instanceId}:{objectId}`) 위키는 형식을 해석하지 않는다.
     *
     * 살아 있는 문서 사이에서 유일하다(부분 유니크 인덱스). 같은 원본이 두 번 들어오면 두 번째
     * 요청은 새 문서를 만들지 않고 이미 있는 문서를 가리킨다 — 중복 문서는 검색·트리·백링크를
     * 전부 두 벌로 만들고 사람이 손으로 지우기 전까지 남는다.
     */
    @Column(name = "import_key", length = 200)
    private String importKey;

    /**
     * 이관 이력 자리 수(V47, WIKI-2). 문서가 버전 k+1로 태어나고 리비전 1..k를 나중에 청크로 채운다 —
     * 청크가 채울 수 있는 범위가 정확히 이 1..k다(그 위 번호는 이관 뒤 사람이 쓴 버전일 수 있다). 0이면 자리 없음.
     */
    @Column(name = "import_history_slots", nullable = false)
    private int importHistorySlots;

    public static Page of(Long spaceId, Long parentId, String title, String content, Long authorId) {
        return of(spaceId, parentId, title, content, authorId, PageType.PAGE, PageStatus.PUBLISHED);
    }

    public static Page of(Long spaceId, Long parentId, String title, String content, Long authorId,
                          PageType type, PageStatus status) {
        Page p = new Page();
        p.spaceId = spaceId;
        p.parentId = parentId;
        // 폴더는 게시 개념이 없다 — 초안으로 만들어달라는 요청이 와도 게시 상태로 고정한다(기획 P3)
        p.type = type == null ? PageType.PAGE : type;
        p.status = p.type == PageType.FOLDER ? PageStatus.PUBLISHED
                : (status == null ? PageStatus.PUBLISHED : status);
        p.title = title;
        p.content = content;
        p.version = 1;
        p.sortOrder = 0L; // 실제 순번은 서비스가 그룹 잠금 아래에서 발급한다
        p.viewCount = 0L;
        p.createdBy = authorId;
        p.updatedBy = authorId;
        p.deletedRoot = false;
        p.archivedRoot = false;
        return p;
    }

    /**
     * 외부 위키에서 옮겨온 문서(W29).
     *
     * `of`와 갈라놓은 이유는 시각 때문이다. 일반 생성은 "지금"이 곧 생성 시각이지만, 이관은 원본의
     * 생성·수정 시각을 그대로 들고 와야 사용자가 보는 "마지막 수정일"이 거짓말을 하지 않는다.
     * 다만 @CreationTimestamp·@UpdateTimestamp가 INSERT 시점에 덮어쓰므로, 실제 보존은 저장 뒤
     * PageRepository.overwriteTimestamps가 한 번 더 눌러 완성한다 — 이 팩토리만으로는 부족하다.
     */
    public static Page imported(Long spaceId, Long parentId, String title, String content, Long authorId,
                                Instant createdAt, Instant updatedAt) {
        return imported(spaceId, parentId, title, content, authorId, createdAt, updatedAt,
                PageType.PAGE, 1);
    }

    /**
     * 타입과 시작 버전을 지정해 옮겨온 문서(W29 M3).
     *
     * type: 원본이 블로그 글이면 BLOG다 — 트리에 넣으면 날짜순으로 읽히는 글이 폴더 밑에 박힌다.
     * version: 원본 이력을 함께 옮길 때 그 개수 + 1이다. 리비전을 1..k로 깔고 현재본을 k+1로
     * 두어야 "모든 버전이 리비전에 있다" 불변식이 이관 문서에서도 성립한다.
     */
    public static Page imported(Long spaceId, Long parentId, String title, String content, Long authorId,
                                Instant createdAt, Instant updatedAt, PageType type, int version) {
        Page p = of(spaceId, parentId, title, content, authorId,
                type == null ? PageType.PAGE : type, PageStatus.PUBLISHED);
        p.createdAt = createdAt;
        p.updatedAt = updatedAt;
        p.version = version < 1 ? 1 : version;
        return p;
    }

    /**
     * 이관 멱등 키를 붙인다(V38). 생성 시 한 번만 — 이미 들어온 문서의 키를 바꿀 일은 없다
     * (바꾸면 그 문서는 원본과의 연결을 잃는다).
     */
    /** 이관 이력 자리를 예약한다(생성 시 한 번). 시작 버전은 {@link #imported}가 slots + 1로 맞춘다. */
    public void reserveImportHistory(int slots) {
        this.importHistorySlots = Math.max(0, slots);
    }

    public void markImportKey(String importKey) {
        this.importKey = importKey == null || importKey.isBlank() ? null
                : truncate(importKey.trim(), 200);
    }

    /**
     * 원본 작성자 표시(V36) — 우리 계정으로 대조하지 못한 문서에만 값이 남는다.
     * 대조에 성공했으면 둘 다 null로 눌러 화면이 평소대로 우리 사용자를 보여주게 한다.
     */
    public void markImportedAuthor(String authorName, String sourceUrl) {
        this.importedAuthorName = authorName == null || authorName.isBlank() ? null
                : truncate(authorName.trim(), 255);
        this.importedSourceUrl = sourceUrl == null || sourceUrl.isBlank() ? null
                : truncate(sourceUrl.trim(), 1024);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    /** 재이관으로 원본이 바뀐 문서를 갱신한다 — 수정 시각도 원본 것으로 되돌린다. */
    public void reimport(String title, String content, Long editorId, Instant updatedAt) {
        edit(title, content, editorId);
        this.updatedAt = updatedAt;
    }

    /** 저장 = 새 버전. 호출부(서비스)가 expectedVersion 검사 후 호출한다. */
    public void edit(String title, String content, Long editorId) {
        this.title = title;
        this.content = content;
        this.version = this.version + 1;
        this.updatedBy = editorId;
    }

    /**
     * 복제 직후 첨부 참조(inline URL)를 사본 첨부로 바꿔치기한다 — 생성 초기화의 일부라
     * version을 올리지 않는다(edit와 구분). 일반 수정 경로에서 부르지 않는다.
     */
    public void rewriteContentForCopy(String content) {
        this.content = content;
    }

    /**
     * 이관 직후 본문의 첨부 참조를 실제 첨부 URL로 바꿔치기한다(W29 M2).
     *
     * 첨부 레코드는 페이지가 있어야 만들 수 있고 본문 참조는 그 id로 걸리므로, 문서를 한 번 쓰고
     * 첨부를 등록한 뒤 본문만 다시 눌러야 한다. 그 눌림은 **같은 저장의 마무리**이지 새 편집이
     * 아니므로 version을 올리지 않는다 — 올리면 이관 문서마다 "v2 수정됨"이 생긴다.
     */
    public void rewriteImportedContent(String content) {
        this.content = content;
    }

    /** 이모지 아이콘 변경(null = 해제) — 메타데이터라 version·리비전을 올리지 않는다(rankTo와 같은 원칙). */
    public void changeIcon(String icon) {
        this.icon = icon;
    }

    /** 스페이스 간 이동 — 이동도 편집이 아니므로 version을 올리지 않는다(rankTo와 같은 원칙). */
    public void moveToSpace(Long newSpaceId, Long newParentId, long sortOrder) {
        this.spaceId = newSpaceId;
        this.parentId = newParentId;
        this.sortOrder = sortOrder;
    }

    public void moveTo(Long newParentId) {
        this.parentId = newParentId;
    }

    /**
     * 트리 이동/재정렬 — 순서는 사용자가 편집 폼에서 보고 있던 값이 아니므로 version을
     * 올리지 않는다(스토어 계약: movePage는 버전 스냅샷 없음). ALM Issue.rankTo와 같은 원칙.
     */
    public void rankTo(Long newParentId, long sortOrder) {
        this.parentId = newParentId;
        this.sortOrder = sortOrder;
    }

    /** 같은 그룹의 다른 페이지들을 1..n으로 다시 매길 때 쓴다. */
    public void resequence(long sortOrder) {
        this.sortOrder = sortOrder;
    }

    /**
     * 휴지통으로 보낸다(V13). 삭제는 편집이 아니므로 version·리비전을 건드리지 않는다 —
     * 복원하면 버린 시점의 버전 그대로 돌아와야 한다.
     */
    public void moveToTrash(Long deleterId, boolean root) {
        this.deletedAt = Instant.now();
        this.deletedBy = deleterId;
        this.deletedRoot = root;
    }

    /**
     * 휴지통에서 되살린다. 원래 부모가 사라졌으면 호출부가 루트(null)를 넘긴다 —
     * 없는 부모를 그대로 두면 트리에서 영영 보이지 않는 고아가 된다.
     */
    public void restoreFromTrash(Long parentId, long sortOrder) {
        this.deletedAt = null;
        this.deletedBy = null;
        this.deletedRoot = false;
        this.parentId = parentId;
        this.sortOrder = sortOrder;
    }

    public boolean isArchived() {
        return archivedAt != null;
    }

    /** 보관은 편집이 아니다 — version·리비전을 건드리지 않는다(휴지통과 같은 규칙). */
    public void archive(Long actorId, boolean root) {
        this.archivedAt = Instant.now();
        this.archivedBy = actorId;
        this.archivedRoot = root;
    }

    /** 자리는 그대로다 — 보관은 이동이 아니라 parent·순번을 건드리지 않는다. */
    public void unarchive() {
        this.archivedAt = null;
        this.archivedBy = null;
        this.archivedRoot = false;
    }

    /**
     * 초안을 게시한다. 이미 게시된 문서면 아무것도 하지 않는다(멱등).
     * 게시는 내용 변경이 아니므로 version을 올리지 않는다 — 리비전도 쌓이지 않는다.
     */
    public void publish() {
        this.status = PageStatus.PUBLISHED;
    }

    /** 소유자 지정(null = 해제). 메타데이터라 version·리비전을 올리지 않는다(changeIcon과 같은 원칙). */
    public void changeOwner(Long ownerId) {
        this.ownerId = ownerId;
    }

    /** 검증 도장. 다시 누르면 시각·주체·유효기간이 통째로 새로 찍힌다(누적 이력은 감사 로그가 가진다). */
    public void verify(Long actorId, Instant until) {
        this.verifiedAt = Instant.now();
        this.verifiedBy = actorId;
        this.verifiedUntil = until;
    }

    public void unverify() {
        this.verifiedAt = null;
        this.verifiedBy = null;
        this.verifiedUntil = null;
    }
}
