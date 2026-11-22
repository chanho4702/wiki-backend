package com.platform.wikibackend.importapi;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 대시보드가 읽는 실제 Prometheus 이름을 고정한다 — 단위·_total 접미사가 두 번 붙던 결함(ops 실측) 회귀 방지. */
class ImportMetricsTest {

    @Test
    void 바이트_카운터는_wiki_import_bytes_total로_긁힌다() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        ImportMetrics metrics = new ImportMetrics(registry);

        metrics.raw(5);
        metrics.part(7);
        String scraped = registry.scrape();

        assertThat(scraped).contains("wiki_import_bytes_total{path=\"raw\"} 5.0");
        assertThat(scraped).contains("wiki_import_bytes_total{path=\"part\"} 7.0");
        assertThat(scraped).doesNotContain("wiki_import_bytes_total_bytes");
    }
}
