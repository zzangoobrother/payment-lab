package com.paymentlab.support;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * 앱 시계와 Mock Gateway 시계를 같은 시각으로 함께 옮기는 테스트 도우미.
 * Mock 시각 변경이 성공한 뒤에만 앱 시계를 바꾼다. 다만 Mock이 변경을 적용하고 응답만 유실된 경우
 * 원격 상태는 알 수 없으므로, 호출 순서만으로 두 시계의 원자적 변경을 보장하지는 않는다.
 */
public class TestTime {

    /** 매 테스트 시작 시 두 시계를 맞추는 기준 시각. */
    public static final Instant BASE_TIME = Instant.parse("2026-12-16T01:00:00Z");

    private final MutableClock clock;
    private final List<MockGatewayClient> mockGateways;

    /** 시계를 함께 맞출 Mock 결제사들(A, B 등). */
    public TestTime(MutableClock clock, MockGatewayClient... mockGateways) {
        this.clock = clock;
        this.mockGateways = List.of(mockGateways);
    }

    public Instant now() {
        return clock.instant();
    }

    /** 앱이 쓰는 시계. 시각을 옮기면 함께 움직인다. */
    public java.time.Clock clock() {
        return clock;
    }

    public void set(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        mockGateways.forEach(gateway -> gateway.setClock(instant));
        clock.set(instant);
    }

    public void advance(Duration duration) {
        set(clock.instant().plus(duration));
    }
}
