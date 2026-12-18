package com.paymentlab.recovery.application;

import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * 미확정 결과 뒤 다음 조회까지의 간격. retry_count 기준 15초 -> 1분 -> 5분(상한)이며 jitter를 곱한다.
 * 최초 예약 간격(TX1 10초, TX2 5초)은 요청 경로가 정한 고정값이라 이 클래스를 쓰지 않는다.
 */
@Component
public class RecoveryBackoff {

    private static final Duration FIRST = Duration.ofSeconds(5);
    private static final Duration SECOND = Duration.ofSeconds(15);
    private static final Duration THIRD = Duration.ofSeconds(60);
    private static final Duration CAP = Duration.ofSeconds(300);

    private final RecoveryJitter jitter;

    public RecoveryBackoff(RecoveryJitter jitter) {
        this.jitter = jitter;
    }

    /**
     * @param retryCountAfterIncrement 이번 결과를 반영해 증가시킨 뒤의 retry_count. 0은 표의 첫 간격(5초)이며
     *                                 작업자 경로는 항상 1 이상을 넘긴다
     */
    public Duration nextDelay(int retryCountAfterIncrement) {
        Duration base = switch (retryCountAfterIncrement) {
            case 0 -> FIRST;
            case 1 -> SECOND;
            case 2 -> THIRD;
            default -> CAP;
        };
        return Duration.ofMillis(Math.round(base.toMillis() * jitter.factor()));
    }
}
