package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.client.RestClient;

class TestTimeTest extends IntegrationTest {

    private static final Duration WINDOW = Duration.ofMinutes(5);

    @Autowired
    Clock clock;

    /** 요청 시각 requestedAt으로 승인을 시도하고 HTTP 상태를 돌려준다. 매번 새 requestId를 쓴다. */
    private int authorizeStatus(Instant requestedAt) {
        return RestClient.builder().baseUrl(IntegrationTest.mockGatewayBaseUrl()).build()
                .post().uri("/v1/authorizations")
                .header("Content-Type", "application/json")
                .body("{\"requestId\":\"" + UUID.randomUUID() + "\",\"amount\":1000,\"authToken\":\"token\","
                        + "\"requestedAt\":\"" + requestedAt + "\"}")
                .exchange((req, res) -> res.getStatusCode().value());
    }

    /** 정확히 5분 전 요청은 승인, 5분보다 1마이크로초 더 지난 요청은 만료여야 Mock 시각이 expected다. */
    private void assertMockClockAt(Instant expected) {
        Instant boundary = expected.minus(WINDOW);
        assertThat(authorizeStatus(boundary)).isEqualTo(200);
        assertThat(authorizeStatus(boundary.minusNanos(1_000))).isEqualTo(410);
    }

    @Test
    void setMovesAppAndMockClocksTogether() {
        Instant target = TestTime.BASE_TIME.plusSeconds(37).plusNanos(123_456_000);

        testTime.set(target);

        assertThat(clock.instant()).isEqualTo(target);
        assertMockClockAt(target);
    }

    @Test
    void advanceMovesBoth() {
        Instant target = TestTime.BASE_TIME.plusSeconds(37).plusNanos(123_456_000);
        testTime.set(target);
        Duration step = Duration.ofSeconds(90).plusNanos(654_321_000);
        Instant expected = target.plus(step);

        testTime.advance(step);

        assertThat(clock.instant()).isEqualTo(expected);
        assertMockClockAt(expected);
    }
}
