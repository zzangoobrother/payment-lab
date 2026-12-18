package com.paymentlab.support;

import java.time.Duration;
import java.time.Instant;

/** 앱 시계와 Mock Gateway 시계를 같은 시각으로 함께 옮기는 테스트 도우미. */
public class TestTime {

    private final MutableClock clock;
    private final MockGatewayClient mockGateway;

    public TestTime(MutableClock clock, MockGatewayClient mockGateway) {
        this.clock = clock;
        this.mockGateway = mockGateway;
    }

    public Instant now() {
        return clock.instant();
    }

    public void set(Instant instant) {
        clock.set(instant);
        mockGateway.setClock(instant);
    }

    public void advance(Duration duration) {
        set(clock.instant().plus(duration));
    }
}
