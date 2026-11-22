package com.platform.wikibackend.common;

/**
 * 받은 바이트가 선언한 지문(sha256)·길이와 다르다 — 422.
 *
 * 400(형식 오류)과 가르는 이유는 엔진의 재시도 판정이다. 형식 오류는 다시 보내도 같지만, 이것은
 * 전송 중 손상일 가능성이 커서 **같은 내용을 다시 보내면 성공할 수 있다**(WIKI-2 E-2.0).
 */
public class IntegrityMismatchException extends RuntimeException {
    public IntegrityMismatchException(String message) {
        super(message);
    }
}
