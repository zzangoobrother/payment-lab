package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 2a 인수 테스트(T03, T04, 확정 미처리). 실제 HTTP 서버에 요청을 보내고,
 * 스케줄러 대신 RecoveryWorker.runOnce를 직접 호출해 복구를 진행한다. 시계는 TestTime으로만 옮긴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RecoveryAcceptanceTest extends IntegrationTest {

    private static final long TIMEOUT_SECONDS = 30;
    private static final long AMOUNT = 80_000;
    private static final String OWNER = "acceptance-worker";

    record Reply(int status, JsonNode json) {
        long paymentId() {
            JsonNode node = json.get("paymentId");
            assertThat(node).as("paymentId 존재 (status=%d, body=%s)", status, json).isNotNull();
            return node.longValue();
        }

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

    @MockitoSpyBean
    PaymentGateway gateway;

    @MockitoSpyBean
    PaymentCompletion completion;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build();

    private Reply send(HttpRequest.Builder builder) throws Exception {
        HttpResponse<String> response = client.send(builder.timeout(Duration.ofSeconds(TIMEOUT_SECONDS)).build(),
                HttpResponse.BodyHandlers.ofString());
        return new Reply(response.statusCode(), jsonMapper.readTree(response.body()));
    }

    private Reply post(String key, String orderRef, String token) throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[{\"method\":\"CARD\","
                + "\"amount\":" + AMOUNT + "}],\"authToken\":\"" + token + "\"}";
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private Reply get(long paymentId) throws Exception {
        return send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/payments/" + paymentId)).GET());
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    private String attemptStatus(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.status FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", String.class, paymentId);
    }

    private String taskColumn(long paymentId, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT t.%s FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id
                JOIN payment_leg l ON l.id = a.leg_id WHERE l.payment_id = ?""".formatted(column),
                String.class, paymentId);
    }

    private long attemptId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", Long.class, paymentId);
    }

    private long entryCount(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                WHERE l.payment_id = ?""", Long.class, paymentId);
    }

    /**
     * 복구로 PAID가 된 최종 상태를 한꺼번에 확인한다. 이어서 예약과 lease가 모두 지날 때까지 시계를 옮겨
     * 다시 실행해도 아무것도 처리하지 않고 호출 수와 원장이 늘지 않는지 본다.
     */
    private void assertRecoveredToPaidAndQuiescent(long paymentId) throws Exception {
        Reply recovered = get(paymentId);
        assertThat(recovered.status()).isEqualTo(200);
        assertThat(recovered.paymentStatus()).isEqualTo("PAID");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ?",
                String.class, paymentId)).isEqualTo("APPROVED");
        assertThat(attemptStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(taskColumn(paymentId, "state")).isEqualTo("DONE");
        assertThat(taskColumn(paymentId, "lease_owner")).isNull();
        assertThat(taskColumn(paymentId, "lease_until")).isNull();
        assertThat(entryCount(paymentId)).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);

        // 작업 lease(기본 30초)보다 더 지난 시각에 다시 실행해도 처리할 작업이 없어야 한다
        testTime.advance(Duration.ofSeconds(31 + 60));
        assertThat(worker.runOnce(OWNER)).isZero();
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
        assertThat(entryCount(paymentId)).isEqualTo(1);
        assertThat(count("payment_entry")).isEqualTo(1);
    }

    /** 응답 유실: Mock은 승인했지만 앱의 읽기 제한(기본 2초)보다 응답이 늦어(3초) 앱은 UNKNOWN을 본다. */
    @Test
    void t03_responseLostIsRecoveredToPaid() throws Exception {
        testOrders.create("O-8001", Channel.ONLINE, AMOUNT);

        Reply first = post("t03-key", "O-8001", "mock-delay-3000");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("UNKNOWN");
        assertThat(count("payment_entry")).isZero();
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(attemptStatus(first.paymentId())).isEqualTo("UNKNOWN");

        // TX2 Unknown은 작업을 정확히 now + 5s로 예약한다
        testTime.advance(Duration.ofSeconds(5));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertRecoveredToPaidAndQuiescent(first.paymentId());
    }

    /** 반영 트랜잭션 실패: 승인은 끝났고 TX2만 실패했으므로 재승인 없이 조회만으로 복구한다. */
    @Test
    void t04_transactionFailureIsRecoveredWithoutReauthorization() throws Exception {
        testOrders.create("O-8002", Channel.ONLINE, AMOUNT);
        // 첫 호출만 실패하고 이후 호출은 실제 메서드를 쓴다
        doThrow(new IllegalStateException("TX2 실패 재현"))
                .doCallRealMethod()
                .when(completion).applyResult(org.mockito.ArgumentMatchers.anyLong(), any());

        Reply first = post("t04-key", "O-8002", "mock-approve");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("PROCESSING");
        long paymentId = first.paymentId();
        long attemptId = attemptId(paymentId);
        assertThat(attemptStatus(paymentId)).isEqualTo("SENDING");
        assertThat(taskColumn(paymentId, "state")).isEqualTo("PENDING");
        assertThat(count("payment_entry")).isZero();

        // 승인 응답이 TX2(applyResult)까지 전달됐고, 거기서 실패했음을 확인한다(결제사 호출 단계 실패가 아님)
        ArgumentCaptor<GatewayResult> captor = ArgumentCaptor.forClass(GatewayResult.class);
        verify(completion, times(1)).applyResult(org.mockito.ArgumentMatchers.eq(attemptId), captor.capture());
        assertThat(captor.getValue()).isInstanceOf(GatewayResult.Approved.class);
        String approvedExtTxId = ((GatewayResult.Approved) captor.getValue()).extTxId();
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
        assertThat(mockGateway.stats().inquireCalls()).isZero();

        // SENDING 작업의 lease는 생성 시각 + 10초
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertRecoveredToPaidAndQuiescent(paymentId);
        assertThat(jdbcTemplate.queryForObject("SELECT ext_tx_id FROM payment_attempt WHERE id = ?",
                String.class, attemptId)).isEqualTo(approvedExtTxId);
    }

    /** 전송 전 중단: 기한 안에서는 NOT_FOUND(UNKNOWN 유지), 기한을 넘기고 나서야 미처리로 확정해 재결제를 허용한다. */
    @Test
    void notSentIsProvenAfterWindowAndOrderCanBePaidAgain() throws Exception {
        testOrders.create("O-8003", Channel.ONLINE, AMOUNT);
        AtomicReference<AuthorizationRequest> original = new AtomicReference<>();
        // 첫 호출은 요청을 보내기 전에 RestClientException이 아닌 예외로 중단한다. 이후 호출은 실제 메서드다
        doAnswer(invocation -> {
            original.set(invocation.getArgument(0));
            throw new IllegalStateException("전송 전 중단 재현");
        }).doCallRealMethod().when(gateway).authorize(any());

        Reply first = post("notsent-key", "O-8003", "mock-approve");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("PROCESSING");
        assertThat(original.get()).isNotNull();
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        long paymentId = first.paymentId();
        assertThat(attemptStatus(paymentId)).isEqualTo("SENDING");

        // 기한 안(경과 10초): Mock에 기록이 없어 NOT_FOUND, Attempt는 UNKNOWN으로 남는다
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(attemptStatus(paymentId)).isEqualTo("UNKNOWN");
        assertThat(taskColumn(paymentId, "last_outcome")).isEqualTo("NOT_FOUND");
        assertThat(taskColumn(paymentId, "state")).isEqualTo("PENDING");
        assertThat(mockRows(original.get().merchantRequestId())).isEmpty();
        assertThat(get(paymentId).paymentStatus()).isEqualTo("UNKNOWN");

        // 5분을 더 옮기면 경과 5분 10초로 기한을 넘는다(정확히 같은 경계가 아니라 초과)
        testTime.advance(Duration.ofMinutes(5));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(get(paymentId).paymentStatus()).isEqualTo("FAILED");
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ?",
                String.class, paymentId)).isEqualTo("FAILED");
        assertThat(attemptStatus(paymentId)).isEqualTo("NOT_SENT");
        assertThat(taskColumn(paymentId, "state")).isEqualTo("DONE");
        assertThat(count("payment_entry")).isZero();

        // 재결제와 늦은 승인 요청 전에, 조회가 판정(NOT_PROCESSED)을 Mock DB에 저장했음을 확인하고 행을 보관한다
        String originalRequestId = original.get().merchantRequestId();
        List<Map<String, Object>> tombstone = mockRows(originalRequestId);
        assertThat(tombstone).hasSize(1);
        assertThat(tombstone.get(0).get("status")).isEqualTo("NOT_PROCESSED");

        // 실패가 확정됐으므로 같은 주문을 다른 멱등 키로 다시 결제할 수 있다
        Reply retried = post("notsent-key-2", "O-8003", "mock-approve");
        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.paymentStatus()).isEqualTo("PAID");
        assertThat(retried.paymentId()).isNotEqualTo(paymentId);

        // 확정 뒤에는 원래 requestId·requestedAt으로 늦게 승인을 요청해도 Mock이 거부한다
        AuthorizationRequest request = original.get();
        assertThat(mockGateway.authorizeStatus(request.merchantRequestId(), request.amount().value(),
                "mock-approve", request.requestedAt())).isEqualTo(410);
        assertThat(count("payment_entry")).isEqualTo(1);
        // 원 requestId의 판정은 그대로다(새 결제의 행은 request_id가 달라 포함되지 않는다)
        assertThat(mockRows(originalRequestId)).isEqualTo(tombstone);
    }

    /** Mock DB(mockpg)에서 requestId의 행 전체(created_at 포함)를 읽는다. */
    private List<Map<String, Object>> mockRows(String requestId) throws Exception {
        try (var connection = mockDbConnection("mockpg");
                var statement = connection.prepareStatement(
                        "SELECT * FROM mock_authorization WHERE request_id = ?")) {
            statement.setString(1, requestId);
            try (var rs = statement.executeQuery()) {
                List<Map<String, Object>> rows = new ArrayList<>();
                int columns = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int c = 1; c <= columns; c++) {
                        row.put(rs.getMetaData().getColumnLabel(c), rs.getObject(c));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }
}
