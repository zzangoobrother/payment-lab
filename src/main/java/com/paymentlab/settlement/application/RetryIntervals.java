package com.paymentlab.settlement.application;

import java.time.Duration;

/** 일별 체인의 재시도 간격(4d 설계 5.3). 영업일과 미완료 회차 이어 가기가 같이 쓴다. */
public final class RetryIntervals {

    private RetryIntervals() {
    }

    /**
     * min(retryMin × 2^(attempts−1), retryMax). 두 배가 상한을 넘기 전에 멈추므로 넘치지 않는다.
     *
     * @param attempts 1 이상
     */
    public static Duration of(int attempts, Duration retryMin, Duration retryMax) {
        Duration interval = retryMin;
        for (int i = 1; i < attempts; i++) {
            if (interval.compareTo(retryMax.dividedBy(2)) > 0) {
                return retryMax;
            }
            interval = interval.multipliedBy(2);
        }
        return interval.compareTo(retryMax) < 0 ? interval : retryMax;
    }
}
