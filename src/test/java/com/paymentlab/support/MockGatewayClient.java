package com.paymentlab.support;

import java.time.Instant;
import java.util.Map;
import org.springframework.http.MediaType;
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

    /** 승인 요청을 직접 보내 HTTP 상태 코드만 돌려준다(4xx·5xx도 예외 없이). */
    public int authorizeStatus(String requestId, long amount, String authToken, Instant requestedAt) {
        return client.post().uri("/v1/authorizations")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("requestId", requestId, "amount", amount, "authToken", authToken,
                        "requestedAt", requestedAt.toString()))
                .exchange((req, res) -> res.getStatusCode().value());
    }

    public void reset() {
        client.post().uri("/admin/reset").retrieve().toBodilessEntity();
    }

    /** Mock Gateway의 시계를 해당 시각으로 고정한다. */
    public void setClock(Instant instant) {
        client.put().uri("/admin/clock")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("instant", instant.toString()))
                .retrieve().toBodilessEntity();
    }

    /** Mock Gateway의 시계를 실제 시각으로 되돌린다. */
    public void resetClock() {
        client.delete().uri("/admin/clock").retrieve().toBodilessEntity();
    }
}
