package com.platform.wikibackend.importapi.upload;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** 이관 업로드 세션의 비동기 검증 풀과 정리 작업(WIKI-2 W2). */
@Configuration(proxyBeanMethods = false)
public class ImportUploadConfiguration {

    /**
     * 재검증(저장 객체를 다시 읽어 sha256 계산) 전용 풀. 수 GB 읽기가 요청 스레드를 붙들지 않게 따로 둔다.
     * 작게 둔다 — 재검증은 위키 재기동·순서 뒤섞임 때만 생기는 예외 경로이고, 넘치면 정리 작업이 나중에 다시 넣는다.
     */
    @Bean(name = "importUploadVerifier", destroyMethod = "shutdown")
    ThreadPoolTaskExecutor importUploadVerifier(
            @Value("${platform.wiki.import.upload.verify-threads:2}") int threads) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("import-verify-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.initialize();
        return executor;
    }

    /** 색인 보류 잡의 마감 재색인 발행 — 한 줄로 순서대로(스페이스 재색인이 동시에 몰려 스트림을 덮지 않게). */
    @Bean(name = "importReindexer", destroyMethod = "shutdown")
    ThreadPoolTaskExecutor importReindexer() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1000);
        executor.setThreadNamePrefix("import-reindex-");
        executor.initialize();
        return executor;
    }

    /**
     * 만료 세션 중단 + 멈춘 VERIFYING 재개. 여러 위키 노드가 같이 돌아도 무해하다 — 중단은 행 잠금 아래에서 한 번만
     * 상태가 바뀌고, 재검증은 몇 번 돌아도 같은 결과로 수렴한다.
     */
    @Component
    @ConditionalOnProperty(name = "platform.wiki.import.upload.janitor.enabled", havingValue = "true",
            matchIfMissing = true)
    @Slf4j
    static class Janitor {

        private final ImportUploadService uploads;
        private final Duration staleVerifying;

        Janitor(ImportUploadService uploads,
                @Value("${platform.wiki.import.upload.janitor.stale-verifying:PT30M}") Duration staleVerifying) {
            this.uploads = uploads;
            this.staleVerifying = staleVerifying;
        }

        @Scheduled(fixedDelayString = "${platform.wiki.import.upload.janitor.interval:PT15M}",
                initialDelayString = "${platform.wiki.import.upload.janitor.initial-delay:PT2M}")
        void sweep() {
            try {
                int aborted = uploads.abortExpired(200);
                int resumed = uploads.resumeStaleVerifications(staleVerifying, 50);
                if (aborted > 0 || resumed > 0) {
                    log.info("이관 업로드 세션 정리: 만료 중단={}, 검증 재개={}", aborted, resumed);
                }
            } catch (RuntimeException e) {
                log.error("이관 업로드 세션 정리 실패", e);
            }
        }
    }
}
