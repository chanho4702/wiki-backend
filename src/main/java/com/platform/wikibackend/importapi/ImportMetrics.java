package com.platform.wikibackend.importapi;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

/**
 * 이관 import 경로 메트릭(WIKI-2 C-9). 잡·문서 id는 라벨로 넣지 않는다(카디널리티) — 그건 엔진 로그 몫이다.
 * 동시 처리 수(wiki_import_requests_inflight)는 {@link ImportBulkhead}가 낸다.
 */
@Component
public class ImportMetrics {

    private final Counter rawBytes;
    private final Counter partBytes;

    public ImportMetrics(MeterRegistry meters) {
        // 이름에 _total·단위를 붙이지 않는다 — Prometheus 이름 규칙이 단위(bytes)와 카운터 접미사(_total)를 붙여
        // wiki_import_bytes_total이 된다. "wiki_import_bytes_total"로 지으면 wiki_import_bytes_total_bytes_total이 됐다(ops 실측).
        this.rawBytes = Counter.builder("wiki_import_bytes").tag("path", "raw")
                .description("이관 import로 받은 첨부 바이트").baseUnit("bytes").register(meters);
        this.partBytes = Counter.builder("wiki_import_bytes").tag("path", "part")
                .description("이관 import로 받은 첨부 바이트").baseUnit("bytes").register(meters);
    }

    public void raw(long bytes) {
        rawBytes.increment(bytes);
    }

    public void part(long bytes) {
        partBytes.increment(bytes);
    }
}
