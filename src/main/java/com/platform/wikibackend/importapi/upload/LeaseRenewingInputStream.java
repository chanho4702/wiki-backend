package com.platform.wikibackend.importapi.upload;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

/**
 * 읽는 동안 일정 간격으로 임차(파트 쓰기 잠금)를 연장하는 스트림(Codex 71 P2).
 *
 * 잠금 기한이 고정이면 느린 링크의 큰 파트(512MiB)가 기한을 넘기고, 그 사이 재시도가 잠금을 가져가 같은 파일·파트를 겹쳐 쓴다.
 * 바이트를 읽는 쪽(저장소 쓰기)이 이 스트림을 당기므로, 읽기 사이사이에 연장한다. 연장이 실패하면(다른 요청이 가져감) 읽기를
 * 끊어 더 이상 저장소를 고치지 않는다 — {@link #lost()}가 true가 된다.
 */
final class LeaseRenewingInputStream extends FilterInputStream {

    private final BooleanSupplier renew;
    private final long intervalNanos;
    private long lastRenew;
    private boolean lost;

    LeaseRenewingInputStream(InputStream in, BooleanSupplier renew, java.time.Duration interval) {
        super(in);
        this.renew = renew;
        this.intervalNanos = interval.toNanos();
        this.lastRenew = System.nanoTime();
    }

    boolean lost() {
        return lost;
    }

    private void check() throws IOException {
        if (lost) throw new IOException("파트 쓰기 잠금을 잃었습니다");
        long now = System.nanoTime();
        if (now - lastRenew < intervalNanos) return;
        lastRenew = now;
        if (!renew.getAsBoolean()) {
            lost = true;
            throw new IOException("파트 쓰기 잠금을 잃었습니다");
        }
    }

    @Override
    public int read() throws IOException {
        check();
        return super.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        check();
        return super.read(b, off, len);
    }
}
