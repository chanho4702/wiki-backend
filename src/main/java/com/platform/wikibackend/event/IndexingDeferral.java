package com.platform.wikibackend.event;

import com.platform.proto.events.v1.EventEnvelope;

/**
 * 이관 잡의 "색인 보류"(WIKI-2 W3, S-50) — 요청 스레드 하나에만 걸리는 스위치.
 *
 * 300만 문서를 옮기며 문서마다 색인 이벤트를 쏘면 Redis Streams → search-service 색인이 운영 검색을
 * 압도한다. import 요청이 `X-Import-Defer-Indexing: true`를 실으면 그 요청 안에서 생기는 **문서·첨부 색인
 * 이벤트만** 발행하지 않고, 잡 마감 때 스페이스 재색인(POST /internal/wiki/import/spaces/{id}/reindex)
 * 한 번으로 보정한다.
 *
 * 스위치가 스레드 지역인 이유: 쓰기 경로(ImportedPageWriter·AttachmentService) 시그니처를 전부 바꾸지 않고
 * 발행 지점 한 곳(EventRelay)에서 거르기 위해서다. 커밋 후 콜백도 같은 요청 스레드에서 돌므로 걸린다.
 * 켜는 곳은 import 요청 필터 하나이고, 요청이 끝나면 반드시 끈다(스레드 풀 재사용).
 * 스페이스 이벤트는 거르지 않는다 — 스페이스 하나는 부하가 아니고, 빠지면 검색 필터 목록이 비어 보인다.
 */
public final class IndexingDeferral {

    private static final ThreadLocal<Boolean> DEFERRED = new ThreadLocal<>();

    private IndexingDeferral() {
    }

    public static void enable() {
        DEFERRED.set(Boolean.TRUE);
    }

    public static void clear() {
        DEFERRED.remove();
    }

    public static boolean active() {
        return Boolean.TRUE.equals(DEFERRED.get());
    }

    /** 보류 중이면 걸러야 하는 이벤트인가 — 문서·첨부 색인 이벤트만. */
    static boolean suppresses(EventEnvelope event) {
        if (!active()) return false;
        return switch (event.getPayloadCase()) {
            case PAGE_CREATED, PAGE_UPDATED, ATTACHMENT_ADDED -> true;
            default -> false;
        };
    }
}
