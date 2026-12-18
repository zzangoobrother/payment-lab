package com.paymentlab.recovery.worker;

import com.paymentlab.gateway.adapter.GatewayProperties;
import com.paymentlab.recovery.application.RecoveryProperties;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 기동 시 작업 lease가 결제사 조회 최대 시간(connectTimeout + readTimeout)보다 긴지 확인한다.
 * 짧으면 조회 도중 다른 작업자가 재선점해 중복 조회가 반복될 수 있어 WARN만 남긴다(기동 실패 아님).
 * 반영 트랜잭션과 실행 지연을 위한 여유는 운영 설정에서 lease에 포함해야 한다.
 */
@Component
public class RecoveryLeaseCheck {

    private static final Logger log = LoggerFactory.getLogger(RecoveryLeaseCheck.class);

    private final RecoveryProperties recovery;
    private final GatewayProperties gateway;

    public RecoveryLeaseCheck(RecoveryProperties recovery, GatewayProperties gateway) {
        this.recovery = recovery;
        this.gateway = gateway;
    }

    @PostConstruct
    void logIfLeaseTooShort() {
        Optional<Map.Entry<String, Duration>> slowest = gateway.providers().entrySet().stream()
                .map(e -> Map.entry(e.getKey(),
                        e.getValue().connectTimeout().plus(e.getValue().readTimeout())))
                .max(Comparator.<Map.Entry<String, Duration>, Duration>comparing(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey));
        slowest.filter(e -> recovery.taskLease().compareTo(e.getValue()) <= 0).ifPresent(e ->
                log.warn("payment.recovery.task-lease가 조회 최대 시간 이하입니다: provider={}, maxInquiryTime={}, "
                        + "taskLease={}", e.getKey(), e.getValue(), recovery.taskLease()));
    }
}
