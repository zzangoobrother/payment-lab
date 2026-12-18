package com.paymentlab.recovery.application;

import java.util.concurrent.ThreadLocalRandom;
import org.springframework.stereotype.Component;

/** 재조회 간격에 곱하는 무작위 계수. 여러 작업이 같은 시각에 몰리지 않게 ±20% 균등 분포로 흩는다. */
@Component
public class RecoveryJitter {

    static final double MIN = 0.8;
    static final double MAX = 1.2;

    /** 0.8 이상 1.2 이하의 계수. 테스트는 이 빈을 1.0 고정 구현으로 대체한다. */
    public double factor() {
        return ThreadLocalRandom.current().nextDouble(MIN, Math.nextUp(MAX));
    }
}
