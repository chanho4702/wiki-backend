package com.platform.wikibackend.attachment;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/** 지나간 바이트 수를 센다 — 선언한 길이(Content-Length)와 실제로 받은 길이를 대조할 때 쓴다. */
public final class CountingInputStream extends FilterInputStream {

    private long count;

    public CountingInputStream(InputStream in) {
        super(in);
    }

    public long count() {
        return count;
    }

    @Override
    public int read() throws IOException {
        int b = super.read();
        if (b >= 0) count++;
        return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int n = super.read(b, off, len);
        if (n > 0) count += n;
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        long skipped = super.skip(n);
        count += skipped;
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false; // reset이 세기를 되돌리지 못하므로 mark를 막는다
    }
}
