package com.platform.wikibackend.importapi;

import com.platform.wikibackend.common.TooManyRequestsException;
import com.platform.wikibackend.config.InternalApi;
import com.platform.wikibackend.event.IndexingDeferral;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.concurrent.Semaphore;

/**
 * import 경로 벌크헤드 + 색인 보류 스위치(WIKI-2 W3, D-12, S-50).
 *
 * 이관 엔진은 노드 여럿이 워커 수십 개로 위키를 두드린다. 그대로 받으면 위키 요청 스레드·DB 커넥션이 이관에
 * 잠겨 사용자 API가 느려진다(성공지표 6: p95 증가 30% 이내). 그래서 import 요청 동시 처리 수를 세마포어로
 * 묶고, 넘치면 **기다리게 하지 않고 즉시** 429 + Retry-After를 준다 — 대기열을 두면 그 대기열이 다시 스레드를 문다.
 *
 * 인터셉터인 이유(WebMvcConfig와 같다): 여기서 던진 예외가 평소 오류 계약 경로를 탄다. 토큰 검사(보안 필터)
 * 뒤에 돌기 때문에 토큰 없는 요청은 자리를 차지하지 못한다.
 */
@Component
public class ImportBulkhead implements HandlerInterceptor {

    private static final String ACQUIRED = ImportBulkhead.class.getName() + ".acquired";

    private final Semaphore permits;
    private final ImportSettings settings;

    public ImportBulkhead(ImportSettings settings, MeterRegistry meters) {
        this.settings = settings;
        this.permits = new Semaphore(settings.getMaxConcurrent());
        Gauge.builder("wiki_import_requests_inflight",
                        () -> settings.getMaxConcurrent() - permits.availablePermits())
                .description("이관 import API 동시 처리 중인 요청 수")
                .register(meters);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!permits.tryAcquire()) {
            throw new TooManyRequestsException("위키가 이관 요청을 처리 중입니다 — 잠시 후 다시 보내세요",
                    settings.getRetryAfterSeconds());
        }
        request.setAttribute(ACQUIRED, Boolean.TRUE);
        if ("true".equalsIgnoreCase(request.getHeader(InternalApi.DEFER_INDEXING_HEADER))) {
            IndexingDeferral.enable();
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        IndexingDeferral.clear();
        if (request.getAttribute(ACQUIRED) != null) {
            request.removeAttribute(ACQUIRED);
            permits.release();
        }
    }

    /** 테스트·관측용 — 지금 남은 자리. */
    public int availablePermits() {
        return permits.availablePermits();
    }

    @Configuration(proxyBeanMethods = false)
    static class Registration implements WebMvcConfigurer {

        private final ImportBulkhead bulkhead;

        Registration(ImportBulkhead bulkhead) {
            this.bulkhead = bulkhead;
        }

        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            registry.addInterceptor(bulkhead).addPathPatterns("/internal/wiki/import/**");
        }
    }
}
