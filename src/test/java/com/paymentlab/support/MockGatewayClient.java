package com.paymentlab.support;

import java.time.Instant;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** 테스트에서 Mock Gateway의 관리용 엔드포인트(/admin)를 호출하는 클라이언트. */
public class MockGatewayClient {

    public record Stats(long authorizeCalls, long approvedCount, long inquireCalls, long cancelCalls,
            long canceledCount, long cancelInquireCalls) {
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

    /** 원거래에 한 번만 소비되는 취소 장애를 예약한다(DELAY_AFTER_SAVE, REJECT, HOLD, DROP_BEFORE_SAVE). */
    public void armCancellationFault(String originalExtTxId, String action, long delayMillis) {
        client.post().uri("/admin/cancellation-faults")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("originalExtTxId", originalExtTxId, "action", action, "delayMillis", delayMillis))
                .retrieve().toBodilessEntity();
    }

    /** HOLD로 멈춘 취소 요청을 확정하고 확정된 상태를 돌려준다. */
    public String releaseCancellation(String cancelRequestId) {
        Map<?, ?> body = client.post().uri("/admin/cancellation-faults/release")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("cancelRequestId", cancelRequestId))
                .retrieve().body(Map.class);
        return (String) body.get("status");
    }

    /** 취소 요청을 직접 보내 HTTP 상태 코드만 돌려준다(4xx·5xx도 예외 없이). */
    public int cancelStatus(String cancelRequestId, String originalExtTxId, long amount, Instant requestedAt) {
        return client.post().uri("/v1/cancellations")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("cancelRequestId", cancelRequestId, "originalExtTxId", originalExtTxId,
                        "amount", amount, "requestedAt", requestedAt.toString()))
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
