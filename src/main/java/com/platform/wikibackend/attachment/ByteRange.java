package com.platform.wikibackend.attachment;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP Range 요청의 단일 바이트 구간 [start, end] (end 포함) — 첨부 부분 응답(206)용.
 *
 * <p>단일 범위만 받는다. 다중 범위·형식 오류·뒤집힌 범위는 {@code null}(Range 무시 → 200 전체)이다 —
 * RFC 9110 §14.2는 서버가 Range를 무시해도 된다고 한다. 미디어 요소는 단일 범위만 보낸다.
 * 파일 밖을 가리키면 {@link #UNSATISFIABLE}(416).
 */
record ByteRange(long start, long end) {

    static final ByteRange UNSATISFIABLE = new ByteRange(-1, -1);

    private static final Pattern SINGLE = Pattern.compile("bytes=(\\d*)-(\\d*)");

    long length() {
        return end - start + 1;
    }

    /** @return 만족 가능한 구간, {@link #UNSATISFIABLE}, 또는 무시할 때 null */
    static ByteRange parse(String header, long total) {
        if (header == null) return null;
        Matcher m = SINGLE.matcher(header.trim());
        if (!m.matches()) return null;
        String first = m.group(1);
        String last = m.group(2);
        try {
            if (first.isEmpty()) {
                if (last.isEmpty()) return null;
                long suffix = Long.parseLong(last);
                if (suffix == 0 || total == 0) return UNSATISFIABLE;
                return new ByteRange(Math.max(0, total - suffix), total - 1);
            }
            long start = Long.parseLong(first);
            Long end = last.isEmpty() ? null : Long.parseLong(last);
            if (end != null && end < start) return null;
            if (start >= total) return UNSATISFIABLE;
            return new ByteRange(start, end == null ? total - 1 : Math.min(end, total - 1));
        } catch (NumberFormatException overflow) {
            return null;
        }
    }
}
