package com.platform.wikibackend.importapi;

import com.platform.common.error.BadRequestException;

/**
 * 이관 멱등 키 형식(WIKI-2 계약 E-2.0) — 출력 가능한 ASCII(0x21~0x7E)만, 최대 200자.
 *
 * 키는 HTTP 헤더(X-Import-Key)로도 오고, 헤더는 비ASCII를 안전하게 싣지 못한다(Java HttpClient는 요청 자체를 거부한다).
 * 엔진은 규칙을 어기는 원본 키를 `{family}:{instance}:{kind}:h-{sha256}`으로 접어 보낸다. 위키는 형식을 해석하지 않지만
 * 이 경계는 지킨다 — 조용히 자르거나 바꾸면 같은 원본이 다른 키가 되어 멱등이 깨진다.
 *
 * **새로 쓰는 경로(문서 생성·첨부·댓글·업로드 세션)에서만** 검증한다. 조회(pages:exists·parentImportKey·trash의
 * expectedImportKey)는 다듬기만 한다 — 규칙 이전에 저장된 키를 찾는 길을 막지 않기 위해서다.
 */
public final class ImportKeys {

    public static final int MAX_LENGTH = 200;

    private ImportKeys() {
    }

    /** 다듬기만 — null·공백은 "키 없음"(null). 조회 경로용. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 쓰기 경로용 — 다듬은 뒤 규칙을 어기면 400. 키가 없으면 null(키는 선택). */
    public static String forWrite(String raw, String field) {
        String key = normalize(raw);
        if (key == null) return null;
        if (key.length() > MAX_LENGTH) {
            throw new BadRequestException(field + "은(는) " + MAX_LENGTH + "자 이하여야 합니다(현재 " + key.length() + "자)");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new BadRequestException(field + "에는 출력 가능한 ASCII(공백 제외)만 쓸 수 있습니다 — "
                        + "비ASCII·200자 초과 키는 해시로 접어 보내세요");
            }
        }
        return key;
    }
}
