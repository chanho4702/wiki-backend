package com.platform.wikibackend.permission;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.wikibackend.TestPages;
import com.platform.wikibackend.domain.Space;
import com.platform.wikibackend.repository.NotificationRepository;
import com.platform.wikibackend.repository.SpaceRepository;
import com.platform.wikibackend.repository.SpaceWatchRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.Map;

import static com.platform.wikibackend.TestAuth.asUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 초안 노출 정책(2026-10-18 사용자 결정, 감사 W-22).
 *
 * 초안은 작성자 + 스페이스 관리자 + 전역 관리자만 조회·목록·트리·검색(라이트)·알림·최근 변경에서 본다.
 * 게시하면 정상 노출된다. 서버가 강제한다 — 화면이 숨기는 것으로는 API·검색·알림으로 샌다.
 * 응답 모양은 바뀌지 않는다(보이는 것만 줄어든다).
 */
@SpringBootTest
@ActiveProfiles("test")
class DraftVisibilityTest {

    static final long AUTHOR = 1L;
    static final long READER = 2L;      // 같은 스페이스 편집자 — 남의 초안은 못 본다
    static final long SPACE_ADMIN = 3L;
    static final long GLOBAL_ADMIN = 4L;

    @Autowired WebApplicationContext context;
    @Autowired SpaceRepository spaces;
    @Autowired SpaceWatchRepository spaceWatches;
    @Autowired NotificationRepository notifications;
    @Autowired FakePermissionClient perms;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired com.platform.wikibackend.repository.CollaborationDraftMetadataRepository collabDrafts;
    MockMvc mvc;
    Space space;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        notifications.deleteAll();
        spaceWatches.deleteAll();
        jdbc.update("delete from page_revision");
        jdbc.update("delete from page_watch");
        collabDrafts.deleteAll();
        TestPages.deleteAll(jdbc);
        spaces.deleteAll();
        perms.reset();
        space = spaces.save(Space.of("draft" + (System.nanoTime() % 100000), "초안", null, AUTHOR));
        for (long u : new long[] {AUTHOR, READER}) {
            perms.allow(u, space.getId(), WikiAction.VIEW);
            perms.allow(u, space.getId(), WikiAction.EDIT);
        }
        perms.allow(SPACE_ADMIN, space.getId(), WikiAction.VIEW);
        perms.allow(SPACE_ADMIN, space.getId(), WikiAction.ADMIN);
        perms.allow(GLOBAL_ADMIN, space.getId(), WikiAction.VIEW);
        perms.allowGlobalAdmin(GLOBAL_ADMIN);
    }

    @Test
    void 초안은_작성자와_관리자만_열_수_있다() throws Exception {
        long draft = create(AUTHOR, null, "작성 중인 기획", "draft");

        open(AUTHOR, draft).andExpect(status().isOk());
        open(SPACE_ADMIN, draft).andExpect(status().isOk());
        open(GLOBAL_ADMIN, draft).andExpect(status().isOk());
        open(READER, draft).andExpect(status().isForbidden());
    }

    @Test
    void 트리와_최근_변경에서_남의_초안과_그_하위가_빠진다() throws Exception {
        long published = create(AUTHOR, null, "게시 문서", "published");
        long draft = create(AUTHOR, null, "초안 폴더", "draft");
        create(AUTHOR, draft, "초안 아래 문서", "published");

        mvc.perform(get("/api/wiki/spaces/{id}/pages/children", space.getId()).with(asUser(READER, "Reader")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(published));
        mvc.perform(get("/api/wiki/spaces/{id}/pages/recent", space.getId()).with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$[*].title", not(hasItem("초안 폴더"))))
                .andExpect(jsonPath("$[*].title", not(hasItem("초안 아래 문서"))));
        mvc.perform(get("/api/wiki/spaces/{id}/pages/search", space.getId()).param("q", "초안")
                        .with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(0));

        // 작성자·관리자는 그대로 본다
        mvc.perform(get("/api/wiki/spaces/{id}/pages/children", space.getId()).with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(2));
        mvc.perform(get("/api/wiki/spaces/{id}/pages/children", space.getId()).with(asUser(SPACE_ADMIN, "Admin")))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void 라이트_검색은_초안_포함을_요청해도_남의_초안을_주지_않는다() throws Exception {
        create(AUTHOR, null, "고유초안제목", "draft");

        search(READER, Map.of("query", "고유초안제목", "includeDrafts", true))
                .andExpect(jsonPath("$.data.search.total").value(0));
        search(AUTHOR, Map.of("query", "고유초안제목", "includeDrafts", true))
                .andExpect(jsonPath("$.data.search.total").value(1));
    }

    @Test
    void 초안_수정은_구독자에게_알리지_않고_게시하면_알린다() throws Exception {
        mvc.perform(put("/api/wiki/spaces/{id}/watch", space.getId()).with(asUser(READER, "Reader")))
                .andExpect(status().isOk());
        long draft = create(AUTHOR, null, "알림 초안", "draft");
        update(AUTHOR, draft, "알림 초안", "고쳤다", 1);

        assertThat(notifications.findByUserIdAndReadAtIsNull(READER)).isEmpty();

        mvc.perform(post("/api/wiki/pages/{id}/publish", draft).with(asUser(AUTHOR, "Author")))
                .andExpect(status().isOk());

        assertThat(notifications.findByUserIdAndReadAtIsNull(READER)).hasSize(1);
        open(READER, draft).andExpect(status().isOk());
    }

    // ── 초안은 볼 수 있는 사람에게도 알리지 않는다(WIKI-3) ──
    // 위 테스트의 READER는 초안을 못 봐서 열람 판정만으로도 빠진다. 스페이스·전역 관리자는 초안을 볼 수 있으므로
    // "게시 전에는 알림을 보내지 않는다"(2026-10-18 결정)는 열람권이 아니라 상태로 막아야 한다.

    @Test
    void 초안에_새로_멘션된_관리자에게도_알리지_않는다() throws Exception {
        long draft = create(AUTHOR, null, "멘션 초안", "draft");
        update(AUTHOR, draft, "멘션 초안",
                "[@관리자](user:" + SPACE_ADMIN + ") [@전역](user:" + GLOBAL_ADMIN + ")", 1);

        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
        assertThat(notifications.findByUserIdAndReadAtIsNull(GLOBAL_ADMIN)).isEmpty();
    }

    @Test
    void 초안_수정은_스페이스를_구독한_관리자에게도_알리지_않는다() throws Exception {
        mvc.perform(put("/api/wiki/spaces/{id}/watch", space.getId()).with(asUser(SPACE_ADMIN, "Admin")))
                .andExpect(status().isOk());
        long draft = create(AUTHOR, null, "구독 초안", "draft");
        update(AUTHOR, draft, "구독 초안", "고쳤다", 1);

        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();

        // 게시는 기다리던 사건이다 — 그때는 간다(PAGE_PUBLISHED 한 건)
        mvc.perform(post("/api/wiki/pages/{id}/publish", draft).with(asUser(AUTHOR, "Author")))
                .andExpect(status().isOk());
        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN))
                .extracting(n -> n.getType())
                .containsExactly(com.platform.wikibackend.domain.Notification.Type.PAGE_PUBLISHED);
    }

    @Test
    void 초안의_공동_편집_커밋도_멘션_알림을_보내지_않는다() throws Exception {
        long draft = create(AUTHOR, null, "공동 초안", "draft");
        collabDrafts.save(com.platform.wikibackend.domain.CollaborationDraftMetadata.of(draft, 1, 1));

        mvc.perform(put("/api/wiki/pages/{id}/collaboration-draft", draft).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"공동 초안\",\"content\":\"[@관리자](user:" + SPACE_ADMIN
                                + ")\",\"expectedPageVersion\":1,\"expectedGeneration\":1}"))
                .andExpect(status().isOk());

        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
    }

    @Test
    void 초안의_댓글도_멘션_구독_알림을_보내지_않는다() throws Exception {
        mvc.perform(put("/api/wiki/spaces/{id}/watch", space.getId()).with(asUser(GLOBAL_ADMIN, "Global")))
                .andExpect(status().isOk());
        long draft = create(AUTHOR, null, "댓글 초안", "draft");

        mvc.perform(post("/api/wiki/pages/{id}/comments", draft).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"[@관리자](user:" + SPACE_ADMIN + ") 봐 주세요\"}"))
                .andExpect(status().is2xxSuccessful());

        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
        assertThat(notifications.findByUserIdAndReadAtIsNull(GLOBAL_ADMIN)).isEmpty();
    }

    @Test
    void 블로그_초안도_목록에서_빠진다() throws Exception {
        create(AUTHOR, null, "블로그 초안", "draft", "blog");
        long post = create(AUTHOR, null, "블로그 게시", "published", "blog");

        mvc.perform(get("/api/wiki/spaces/{id}/blog", space.getId()).with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(post));
        mvc.perform(get("/api/wiki/spaces/{id}/blog", space.getId()).with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void 라벨_집계와_제안에서_남의_초안_라벨은_세지_않는다() throws Exception {
        long draft = create(AUTHOR, null, "라벨 초안", "draft");
        long open = create(AUTHOR, null, "라벨 게시", "published");
        labels(draft, "[\"비밀기획\",\"공통\"]");
        labels(open, "[\"공통\"]");

        mvc.perform(get("/api/wiki/spaces/{id}/labels", space.getId()).with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("공통"))
                .andExpect(jsonPath("$[0].count").value(1));
        mvc.perform(get("/api/wiki/labels").param("q", "비밀").with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/wiki/spaces/{id}/labels", space.getId()).with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void 초안_아래_문서의_조상_경로와_백링크로_초안이_새지_않는다() throws Exception {
        long draft = create(AUTHOR, null, "숨은 초안 부모", "draft");
        long child = create(AUTHOR, draft, "초안 아래", "published");
        long target = create(AUTHOR, null, "링크 대상", "published");
        update(AUTHOR, draft, "숨은 초안 부모", "[[링크 대상]]", 1);

        // 초안 아래 문서는 초안과 함께 가려진다 — 브레드크럼으로 초안 제목을 캐낼 수 없다
        mvc.perform(get("/api/wiki/pages/{id}/ancestors", child).with(asUser(READER, "Reader")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/wiki/pages/paths").param("id", String.valueOf(child)).with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/wiki/pages/{id}/backlinks", target).with(asUser(READER, "Reader")))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/wiki/pages/{id}/backlinks", target).with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void 초안_공유는_거부된다() throws Exception {
        long draft = create(AUTHOR, null, "공유 초안", "draft");

        // 조용히 건너뛰지 않는다 — 공유한 사람이 왜 아무도 못 받는지 알아야 한다(프론트 계약 2026-10-18)
        mvc.perform(post("/api/wiki/pages/{id}/share", draft).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[" + READER + "," + SPACE_ADMIN + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("초안은 공유할 수 없습니다. 게시한 뒤 공유하세요"));
        assertThat(notifications.findByUserIdAndReadAtIsNull(READER)).isEmpty();
        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
    }

    // ── 초안 아래의 게시 문서도 알리지 않는다(2026-12-12 사용자 결정, WIKI-3) ──
    // 하위는 초안과 함께 가려지지만 관리자는 볼 수 있어, 문서 자신의 상태만 보면 관리자에게 샌다.

    @Test
    void 초안_아래_게시_문서도_상위를_게시하기_전에는_알리지_않는다() throws Exception {
        mvc.perform(put("/api/wiki/spaces/{id}/watch", space.getId()).with(asUser(SPACE_ADMIN, "Admin")))
                .andExpect(status().isOk());
        long draft = create(AUTHOR, null, "상위 초안", "draft");
        long mid = create(AUTHOR, draft, "중간 게시", "published");
        long leaf = create(AUTHOR, mid, "손자 게시", "published"); // 바로 위가 아니라 조상이 초안인 경우
        update(AUTHOR, leaf, mid, "손자 게시", "[@전역](user:" + GLOBAL_ADMIN + ")", 1);
        mvc.perform(post("/api/wiki/pages/{id}/comments", leaf).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"body\":\"[@관리자](user:" + SPACE_ADMIN + ") 봐 주세요\"}"))
                .andExpect(status().is2xxSuccessful());

        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
        assertThat(notifications.findByUserIdAndReadAtIsNull(GLOBAL_ADMIN)).isEmpty();

        // 상위를 게시하면 하위도 평소대로 알린다
        mvc.perform(post("/api/wiki/pages/{id}/publish", draft).with(asUser(AUTHOR, "Author")))
                .andExpect(status().isOk());
        notifications.deleteAll();
        update(AUTHOR, leaf, mid, "손자 게시", "다시 고쳤다", 2);
        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN))
                .extracting(n -> n.getPageId()).containsExactly(leaf);
    }

    @Test
    void 초안_아래_게시_문서의_공유는_이유를_알리며_거부된다() throws Exception {
        long draft = create(AUTHOR, null, "공유 상위 초안", "draft");
        long child = create(AUTHOR, draft, "공유 하위", "published");

        mvc.perform(post("/api/wiki/pages/{id}/share", child).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userIds\":[" + READER + "," + SPACE_ADMIN + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("초안 아래에 있는 문서는 공유할 수 없습니다. 상위 초안을 게시한 뒤 공유하세요"));
        assertThat(notifications.findByUserIdAndReadAtIsNull(SPACE_ADMIN)).isEmpty();
    }

    // ── 내 초안 목록·편집 가능 여부(프론트 계약 2026-10-18) ──

    @Test
    void 내_초안은_최근_편집순으로_나만_본다() throws Exception {
        long older = create(AUTHOR, null, "옛 초안", "draft");
        long newer = create(AUTHOR, null, "새 초안", "draft");
        create(AUTHOR, null, "게시 문서", "published");
        create(READER, null, "남의 초안", "draft");
        update(AUTHOR, older, "옛 초안", "고쳤다", 1); // 최근 편집이 맨 앞

        mvc.perform(get("/api/wiki/drafts").with(asUser(AUTHOR, "Author")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].page.id").value(older))
                .andExpect(jsonPath("$[1].page.id").value(newer))
                .andExpect(jsonPath("$[0].spaceId").value(String.valueOf(space.getId())))
                .andExpect(jsonPath("$[0].spaceName").value("초안"));
        mvc.perform(get("/api/wiki/drafts").param("limit", "1").with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void 단건_조회는_편집_가능_여부를_준다() throws Exception {
        long page = create(AUTHOR, null, "편집 가능?", "published");

        open(AUTHOR, page).andExpect(jsonPath("$.canEdit").value(true));
        open(GLOBAL_ADMIN, page).andExpect(jsonPath("$.canEdit").value(false)); // VIEW만 있다
        mvc.perform(post("/api/wiki/pages/{id}/archive", page).with(asUser(AUTHOR, "Author")))
                .andExpect(status().isOk());
        open(AUTHOR, page).andExpect(jsonPath("$.canEdit").value(false)); // 보관 문서는 읽기 전용
    }

    /** 권한을 잃은 초안이 앞쪽에 몰려 있어도 limit만큼 채운다(Codex 리뷰 2026-10-18). */
    @Test
    void 내_초안은_볼_수_없는_초안이_앞에_있어도_limit만큼_채운다() throws Exception {
        long older1 = create(AUTHOR, null, "보이는 초안 1", "draft");
        long older2 = create(AUTHOR, null, "보이는 초안 2", "draft");
        Space lost = spaces.save(Space.of("lost" + (System.nanoTime() % 100000), "잃은", null, AUTHOR));
        perms.allow(AUTHOR, lost.getId(), WikiAction.VIEW);
        perms.allow(AUTHOR, lost.getId(), WikiAction.EDIT);
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/api/wiki/pages").with(asUser(AUTHOR, "Author"))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"spaceId\":" + lost.getId() + ",\"title\":\"잃을 초안 " + i
                                    + "\",\"content\":\"본문\",\"status\":\"draft\"}"))
                    .andExpect(status().isCreated());
        }
        perms.revokeSpaceGrants(lost.getId()); // 더 최근 초안 3건의 스페이스 권한을 잃었다

        mvc.perform(get("/api/wiki/drafts").param("limit", "2").with(asUser(AUTHOR, "Author")))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].page.id").value(older2))
                .andExpect(jsonPath("$[1].page.id").value(older1));
    }

    // ── 도우미 ──

    private void labels(long pageId, String json) throws Exception {
        mvc.perform(put("/api/wiki/pages/{id}/labels", pageId).with(asUser(AUTHOR, "Author"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"labels\":" + json + "}"))
                .andExpect(status().isOk());
    }

    private ResultActions open(long userId, long pageId) throws Exception {
        return mvc.perform(get("/api/wiki/pages/{id}", pageId).with(asUser(userId, "u" + userId)));
    }

    private long create(long userId, Long parentId, String title, String status) throws Exception {
        return create(userId, parentId, title, status, "page");
    }

    private long create(long userId, Long parentId, String title, String status, String type) throws Exception {
        String body = mvc.perform(post("/api/wiki/pages").with(asUser(userId, "u" + userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"spaceId\":" + space.getId() + ",\"parentId\":" + parentId
                                + ",\"title\":\"" + title + "\",\"content\":\"본문\",\"status\":\"" + status
                                + "\",\"type\":\"" + type + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asLong();
    }

    private void update(long userId, long pageId, String title, String content, int expectedVersion) throws Exception {
        update(userId, pageId, null, title, content, expectedVersion);
    }

    private void update(long userId, long pageId, Long parentId, String title, String content, int expectedVersion)
            throws Exception {
        mvc.perform(put("/api/wiki/pages/{id}", pageId).with(asUser(userId, "u" + userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"" + title + "\",\"content\":\"" + content
                                + "\",\"parentId\":" + parentId + ",\"expectedVersion\":" + expectedVersion + "}"))
                .andExpect(status().isOk());
    }

    private ResultActions search(long userId, Map<String, Object> input) throws Exception {
        String body = json.writeValueAsString(Map.of(
                "operationName", "Search",
                "query", "query Search($input: SearchInput!) { search(input: $input) { total } }",
                "variables", Map.of("input", input)));
        return mvc.perform(post("/graphql").with(asUser(userId, "u" + userId))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }
}
