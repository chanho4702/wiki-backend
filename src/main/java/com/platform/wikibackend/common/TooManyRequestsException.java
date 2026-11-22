package com.platform.wikibackend.common;

/** 처리 한도 초과 — 429 + Retry-After. 엔진은 시도 횟수를 소모하지 않고 기다렸다 다시 보낸다(WIKI-2 E-2.0). */
public class TooManyRequestsException extends RuntimeException {

    private final int retryAfterSeconds;

    public TooManyRequestsException(String message, int retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public int getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
