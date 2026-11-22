package com.platform.wikibackend.config;

/**
 * 내부 서비스 전용 경로(`/internal/**`)의 계약 상수.
 *
 * 토큰 검사 자체는 common-starter의 {@link com.platform.common.security.InternalTokenFilter}가 한다(P-07,
 * 2026-10-18 — 서비스마다 갈라져 있던 사본을 하나로). 여기는 위키만의 것(누구를 대신하는가 헤더, 역할 이름,
 * 거부 문구)만 남긴다.
 */
public final class InternalApi {

    private InternalApi() {
    }

    /** 공유 비밀 헤더 — 플랫폼 표준(스타터와 같은 값). */
    public static final String TOKEN_HEADER = com.platform.common.security.InternalTokenFilter.DEFAULT_HEADER;

    /** 잡 요청자 id — 감사·createdBy 폴백. 값 검증은 컨트롤러가 한다(형식 오류는 403이 아니라 400). */
    public static final String ACTOR_HEADER = "X-Actor-Id";

    /** 이관 멱등 키(WIKI-2) — 엔진이 정하는 불투명 문자열. 같은 키 재요청은 새로 쓰지 않고 기존 결과를 돌려준다. */
    public static final String IMPORT_KEY_HEADER = "X-Import-Key";

    /** "true"면 그 import 요청의 문서·첨부 색인 이벤트를 보류한다(WIKI-2, 잡 마감에 스페이스 재색인). */
    public static final String DEFER_INDEXING_HEADER = "X-Import-Defer-Indexing";

    public static final String ROLE = "INTERNAL";

    /** 거부 본문 문구 — 예전 위키 필터·거부 핸들러와 같은 값을 유지한다(호출자 계약). */
    public static final String DENIED_MESSAGE = "내부 전용 경로입니다.";
}
