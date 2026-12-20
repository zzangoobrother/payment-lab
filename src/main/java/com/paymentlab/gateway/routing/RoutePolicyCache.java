package com.paymentlab.gateway.routing;

import jakarta.annotation.PostConstruct;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 활성 라우팅 정책 스냅샷을 메모리에 들고 주기적으로 갱신한다.
 * 기동 시 적재에 실패하면 기동이 실패한다. 이후 갱신이 실패하면 이전 스냅샷을 유지한다.
 */
@Component
@EnableConfigurationProperties(RoutingProperties.class)
public class RoutePolicyCache {

    private static final Logger log = LoggerFactory.getLogger(RoutePolicyCache.class);

    private final RoutePolicyLoader loader;
    private final AtomicReference<RoutePolicySnapshot> snapshot = new AtomicReference<>();

    public RoutePolicyCache(RoutePolicyLoader loader) {
        this.loader = loader;
    }

    @PostConstruct
    void loadOnStartup() {
        snapshot.set(loader.load());
    }

    /** 현재 스냅샷. */
    public RoutePolicySnapshot current() {
        return snapshot.get();
    }

    /** 다시 적재해 스냅샷을 통째로 교체한다. 검증에 실패하면 예외를 던지고 이전 스냅샷을 유지한다. */
    public void reload() {
        snapshot.set(loader.load());
    }

    @Scheduled(
            fixedDelayString = "${payment.routing.refresh-interval:30s}",
            initialDelayString = "${payment.routing.refresh-interval:30s}")
    void refresh() {
        try {
            reload();
        } catch (RoutePolicyLoader.PolicyValidationException e) {
            // 검증 예외의 메시지는 고정 사유와 버전뿐이다
            log.error("라우팅 정책 갱신 실패, 이전 스냅샷 유지: keptVersion={}, failure={}",
                    current().version(), e.getMessage());
        } catch (RuntimeException e) {
            // 그 밖의 예외는 메시지에 SQL·입력값이 섞일 수 있어 유형만 남긴다
            log.error("라우팅 정책 갱신 실패, 이전 스냅샷 유지: keptVersion={}, failureType={}",
                    current().version(), e.getClass().getName());
        }
    }
}
