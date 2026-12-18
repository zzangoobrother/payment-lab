package com.paymentlab.support;

import org.springframework.web.client.RestClient;

/** 테스트에서 Mock Gateway의 관리용 엔드포인트(/admin)를 호출하는 클라이언트. */
public class MockGatewayClient {

    public record Stats(long authorizeCalls, long approvedCount, long inquireCalls) {
    }

    private final RestClient client;

    public MockGatewayClient(String baseUrl) {
        this.client = RestClient.builder().baseUrl(baseUrl).build();
    }

    public Stats stats() {
        return client.get().uri("/admin/stats").retrieve().body(Stats.class);
    }

    public void reset() {
        client.post().uri("/admin/reset").retrieve().toBodilessEntity();
    }
}
