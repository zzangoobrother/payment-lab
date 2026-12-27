package com.paymentlab.recovery.application;

import java.time.Duration;
import org.springframework.stereotype.Component;

/**
 * 재예약 간격. 5초 -> 15초 -> 1분 -> 5분(상한)이며 jitter를 곱한다. 두 용도로 쓴다.
 * 결제사 미확정 재예약은 RecoveryTask.retriesBefore(outcome) + 1을, 반영 실패 재예약(RecoveryFailureRecorder)은 증가 전 apply_failure_count를 넘긴다.
 * 그래서 반영 실패의 첫 간격은 5초이고 미확정의 첫 간격(retry_count 0 -> 1)은 15초다.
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
     * @param attemptIndex 간격 표의 위치. 0은 첫 간격(5초), 1은 15초, 2는 1분, 3 이상은 5분이다.
     *                     결제사 미확정은 retriesBefore(outcome) + 1, 반영 실패는 증가 전 apply_failure_count
     */
    public Duration nextDelay(int attemptIndex) {
        Duration base = switch (attemptIndex) {
            case 0 -> FIRST;
            case 1 -> SECOND;
            case 2 -> THIRD;
            default -> CAP;
        };
        return Duration.ofMillis(Math.round(base.toMillis() * jitter.factor()));
    }
}
