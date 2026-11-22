package com.platform.wikibackend.support;

import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 시드로 결정되는 바이트 스트림 — 대용량 업로드 테스트가 파일·배열 없이 수백 MB를 흘리게 한다(WIKI-2).
 * 같은 (seed, offset, length)면 언제나 같은 바이트다. 메모리는 버퍼 하나뿐이다.
 */
public final class SyntheticBytes extends InputStream {

    private final long seed;
    private final long end;
    private long position;

    private SyntheticBytes(long seed, long offset, long length) {
        this.seed = seed;
        this.position = offset;
        this.end = offset + length;
    }

    /** 전체 [0, length)의 스트림. */
    public static SyntheticBytes of(long seed, long length) {
        return new SyntheticBytes(seed, 0, length);
    }

    /** [offset, offset+length) 구간 — 파트 하나를 만들 때 쓴다. */
    public static SyntheticBytes slice(long seed, long offset, long length) {
        return new SyntheticBytes(seed, offset, length);
    }

    /** 위치 p의 바이트 — 위치만으로 정해져 구간을 어디서 잘라도 이어 붙이면 전체와 같다. */
    static int byteAt(long seed, long p) {
        long z = seed * 0x9E3779B97F4A7C15L + p;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) ((z ^ (z >>> 31)) & 0xFF);
    }

    @Override
    public int read() {
        if (position >= end) return -1;
        return byteAt(seed, position++);
    }

    @Override
    public int read(byte[] b, int off, int len) {
        if (position >= end) return -1;
        int n = (int) Math.min(len, end - position);
        for (int i = 0; i < n; i++) b[off + i] = (byte) byteAt(seed, position++);
        return n;
    }

    public static String sha256(long seed, long offset, long length) {
        try (SyntheticBytes in = slice(seed, offset, length)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf, 0, buf.length)) > 0) d.update(buf, 0, n);
            return HexFormat.of().formatHex(d.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

}
