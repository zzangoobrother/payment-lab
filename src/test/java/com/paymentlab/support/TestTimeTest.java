package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.RestClient;

class TestTimeTest extends IntegrationTest {

    private static final Instant T = Instant.parse("2026-12-16T01:00:00Z");

    @Autowired
    TestTime testTime;
    @Autowired
    Clock clock;

    /** 시각 t에 요청 시각 requestedAt으로 승인을 시도하고 HTTP 상태를 돌려준다. */
    private int authorizeStatus(Instant requestedAt) {
        return RestClient.builder().baseUrl(IntegrationTest.mockGatewayBaseUrl()).build()
                .post().uri("/v1/authorizations")
                .header("Content-Type", "application/json")
                .body("{\"requestId\":\"" + java.util.UUID.randomUUID() + "\",\"amount\":1000,\"authToken\":\"token\",\"requestedAt\":\""
                        + requestedAt + "\"}")
                .exchange((req, res) -> res.getStatusCode().value());
    }

    @Test
    void setMovesAppAndMockClocksTogether() {
        testTime.set(T);

        assertThat(clock.instant()).isEqualTo(T);
        // 앱 시계가 아니라 Mock 시계가 t이므로 t-4m은 기한 내, t-6m은 기한 초과
        assertThat(authorizeStatus(T.minus(Duration.ofMinutes(4)))).isEqualTo(200);
        assertThat(authorizeStatus(T.minus(Duration.ofMinutes(6)))).isEqualTo(410);
    }

    @Test
    void advanceMovesBoth() {
        testTime.set(T);
        testTime.advance(Duration.ofMinutes(10));

        assertThat(clock.instant()).isEqualTo(T.plus(Duration.ofMinutes(10)));
        // Mock 시계가 t+10m으로 옮겨졌으므로 t 시점 요청은 이제 기한 초과
        assertThat(authorizeStatus(T)).isEqualTo(410);
        assertThat(authorizeStatus(T.plus(Duration.ofMinutes(8)))).isEqualTo(200);
    }
}
