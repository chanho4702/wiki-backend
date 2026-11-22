package com.platform.wikibackend.common;

/** 상한을 넘는 업로드 — 413. 다시 보내도 같으므로 엔진은 재시도하지 않는다(raw 초과면 세션 경로로 바꾼다). */
public class PayloadTooLargeException extends RuntimeException {
    public PayloadTooLargeException(String message) {
        super(message);
    }
}
