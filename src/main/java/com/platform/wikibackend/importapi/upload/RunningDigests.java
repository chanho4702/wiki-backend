package com.platform.wikibackend.importapi.upload;

import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 세션별 "지금까지 순서대로 받은 파트"의 전체 sha256(이 노드 메모리).
 *
 * 파트가 1, 2, 3… 순서로 이 노드에 들어오는 동안 전체 해시를 이어 계산해 두면, complete가 수 GB 객체를
 * 다시 읽지 않고 즉시 검증을 끝낸다. 위키가 재기동했거나, 파트가 순서 없이 왔거나, 다른 노드로 갔으면
 * 이어지지 않는다 — 그때는 complete가 저장 객체를 스트리밍으로 다시 읽어 검증한다(VERIFYING). 그래서 이
 * 표는 **최적화일 뿐 정확성의 근거가 아니다** — 날아가도 결과는 같다.
 *
 * 다이제스트 상태는 수백 바이트라 세션 1만 개여도 수 MB다. 그래도 상한을 둔다(넘으면 추적하지 않음).
 */
@Component
public class RunningDigests {

    static final int MAX_TRACKED = 10_000;

    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    private static final class State {
        int nextPart = 1;
        MessageDigest digest = newDigest();
    }

    /**
     * 파트 n을 받기 직전에 부른다. n이 "다음 차례"면 지금까지의 다이제스트 사본을 돌려준다 — 파트가 실패하면
     * 사본만 버리면 되고, 성공하면 {@link #advance}로 갈아 끼운다. 차례가 아니면 null(이 파트는 추적 밖).
     */
    public MessageDigest candidate(String sessionId, int partNumber) {
        if (partNumber == 1 && !states.containsKey(sessionId) && states.size() < MAX_TRACKED) {
            states.putIfAbsent(sessionId, new State());
        }
        State state = states.get(sessionId);
        if (state == null) return null;
        synchronized (state) {
            if (state.nextPart != partNumber) return null;
            try {
                return (MessageDigest) state.digest.clone();
            } catch (CloneNotSupportedException e) {
                states.remove(sessionId);
                return null;
            }
        }
    }

    /** 파트 n이 기록된 뒤 부른다 — 그 사이 누가 먼저 같은 차례를 채웠으면 아무것도 하지 않는다. */
    public void advance(String sessionId, int partNumber, MessageDigest updated) {
        State state = states.get(sessionId);
        if (state == null || updated == null) return;
        synchronized (state) {
            if (state.nextPart == partNumber) {
                state.digest = updated;
                state.nextPart++;
            }
        }
    }

    /** 1..partCount가 전부 순서대로 들어왔으면 전체 sha256(hex). 아니면 비어 있다. 어느 쪽이든 추적을 끝낸다. */
    public Optional<String> finish(String sessionId, int partCount) {
        State state = states.remove(sessionId);
        if (state == null) return Optional.empty();
        synchronized (state) {
            if (state.nextPart != partCount + 1) return Optional.empty();
            return Optional.of(HexFormat.of().formatHex(state.digest.digest()));
        }
    }

    public void forget(String sessionId) {
        states.remove(sessionId);
    }

    static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", e);
        }
    }
}
