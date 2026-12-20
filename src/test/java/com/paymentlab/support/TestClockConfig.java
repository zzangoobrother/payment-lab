package com.paymentlab.support;

import org.springframework.beans.factory.annotation.Qualifier;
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

    /** 결제사 A용 클라이언트. 한정자 없이 주입하면 A가 들어온다. */
    @Bean
    @Primary
    MockGatewayClient mockGatewayClient() {
        return new MockGatewayClient(IntegrationTest.mockGatewayBaseUrl());
    }

    /** 결제사 B용 클라이언트. */
    @Bean
    MockGatewayClient mockGatewayB() {
        return new MockGatewayClient(IntegrationTest.mockGatewayBBaseUrl());
    }

    @Bean
    TestTime testTime(MutableClock mutableClock, MockGatewayClient mockGatewayClient,
            @Qualifier("mockGatewayB") MockGatewayClient mockGatewayB) {
        return new TestTime(mutableClock, mockGatewayClient, mockGatewayB);
    }
}
