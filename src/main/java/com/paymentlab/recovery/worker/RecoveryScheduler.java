package com.paymentlab.recovery.worker;

import com.paymentlab.recovery.application.RecoveryWorker;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 복구 작업자를 주기적으로 실행한다. fixedDelay라 이전 실행이 끝나기 전에 다음 실행이 시작되지 않는다.
 * lease_owner는 64자 상한이므로 인스턴스마다 UUID 문자열(36자) 하나를 쓴다.
 */
public class RecoveryScheduler {

    private static final Logger log = LoggerFactory.getLogger(RecoveryScheduler.class);

    private final RecoveryWorker worker;
    private final String owner;

    public RecoveryScheduler(RecoveryWorker worker) {
        this(worker, UUID.randomUUID().toString());
    }

    RecoveryScheduler(RecoveryWorker worker, String owner) {
        this.worker = worker;
        this.owner = owner;
    }

    @Scheduled(fixedDelayString = "${payment.recovery.poll-interval}")
    public void run() {
        try {
            worker.runOnce(owner);
        } catch (RuntimeException e) {
            log.error("복구 작업 실행 실패: exception={}", e.getClass().getSimpleName());
        }
    }
}
