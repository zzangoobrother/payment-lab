package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Phase 3 인수 테스트(T08b). 결제·취소 API는 실제 HTTP로 호출하고, 작업자는 runOnce를 직접 부른다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PointAcceptanceTest extends IntegrationTest {

    private static final long MEMBER_ID = 1L;
    private static final long TIMEOUT_SECONDS = 30;
    private static final String OWNER = "point-acceptance-worker";
    /** 앱 read timeout(2초)을 넘기는 결제사 지연. */
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

    record Reply(int status, JsonNode json) {
        String paymentStatus() {
            JsonNode node = json.get("status");
            assertThat(node).as("status 존재 (http=%d, body=%s)", status, json).isNotNull();
            return node.stringValue();
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    JsonMapper jsonMapper;
    @Autowired
    RecoveryWorker worker;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build();

    private Reply send(HttpRequest.Builder builder) throws Exception {
        HttpResponse<String> response = client.send(builder.timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), jsonMapper.readTree(response.body()));
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private long paid(String orderRef, long amount, String legs, String extra) throws Exception {
        testOrders.create(orderRef, Channel.ONLINE, amount);
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[" + legs + "]" + extra
                + "}";
        Reply reply = send(request("/v1/payments").header("Content-Type", "application/json")
                .header("Idempotency-Key", "pay-" + orderRef).POST(HttpRequest.BodyPublishers.ofString(json)));
        assertThat(reply.status()).isEqualTo(201);
        assertThat(reply.paymentStatus()).isEqualTo("PAID");
        return reply.json().get("paymentId").longValue();
    }

    private Reply cancel(long paymentId, String key) throws Exception {
        return send(request("/v1/payments/" + paymentId + "/cancel").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    private long count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Long.class, args);
    }

    private long restoreCount() {
        return count("SELECT COUNT(*) FROM point_ledger WHERE action = 'RESTORE'");
    }

    private void earn(long amount) {
        testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    /** T08b: 복합결제의 카드 취소 응답 유실. 조회로 확정하면서 포인트를 정확히 한 번 복원한다. */
    @Test
    void t08bLostCancelResponseRestoresExactlyOnce() throws Exception {
        earn(30_000);
        long paymentId = paid("O-T08B", 100_000,
                "{\"method\":\"CARD\",\"amount\":80000},{\"method\":\"POINT\",\"amount\":20000}",
                ",\"authToken\":\"mock-approve\"");
        String extTxId = jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM payment_attempt WHERE operation = 'AUTHORIZE'", String.class);
        mockGateway.armCancellationFault(extTxId, "DELAY_AFTER_SAVE", OVER_READ_TIMEOUT_MILLIS);

        Reply first = cancel(paymentId, "t08b-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");
        assertThat(restoreCount()).isZero();

        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        Reply replay = cancel(paymentId, "t08b-key");
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.paymentStatus()).isEqualTo("CANCELED");
        assertThat(restoreCount()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        // I-03: Leg별 취소 원장 1건이고 합계가 승인 합계와 같다
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'")).isEqualTo(2);
        assertThat(count("SELECT SUM(amount) FROM payment_entry WHERE action = 'CANCEL'")).isEqualTo(100_000);
        // I-04
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals().balance()).isEqualTo(30_000);
    }

    /** P-5: 포인트 단독 결제 취소는 결제사 없이 200으로 끝나고, 같은 키 재요청도 200이다. */
    @Test
    void pointOnlyCancelOverHttp() throws Exception {
        earn(30_000);
        long paymentId = paid("O-P5", 20_000, "{\"method\":\"POINT\",\"amount\":20000}", "");

        Reply first = cancel(paymentId, "p5-key");
        Reply replay = cancel(paymentId, "p5-key");

        assertThat(first.status()).isEqualTo(200);
        assertThat(first.paymentStatus()).isEqualTo("CANCELED");
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.paymentStatus()).isEqualTo("CANCELED");
        assertThat(restoreCount()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }
}
