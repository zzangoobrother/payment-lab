package com.paymentlab.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** 운영 Clock 대신 조정 가능한 시계를 주 빈으로 등록한다. */
@TestConfiguration
public class TestClockConfig {

    @Bean
    @Primary
    MutableClock mutableClock() {
        return new MutableClock(TestTime.BASE_TIME);
    }

    @Bean
    MockGatewayClient mockGatewayClient() {
        return new MockGatewayClient(IntegrationTest.mockGatewayBaseUrl());
    }

    @Bean
    TestTime testTime(MutableClock mutableClock, MockGatewayClient mockGatewayClient) {
        return new TestTime(mutableClock, mockGatewayClient);
    }
}
