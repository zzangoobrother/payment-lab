package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.CancelCompletion;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 2b 인수 테스트(T08a와 취소 복구·격리). 결제·취소·운영 API는 실제 HTTP로 호출하고,
 * 스케줄러 대신 RecoveryWorker.runOnce를 직접 호출한다. 시계는 TestTime으로만 옮긴다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CancelAcceptanceTest extends IntegrationTest {

    private static final long TIMEOUT_SECONDS = 30;
    private static final long AMOUNT = 80_000;
    private static final String OWNER = "acceptance-worker";
    private static final String OPERATOR = "op-acceptance";
    /** 앱 read timeout(2초)을 넘기는 결제사 지연. */
    private static final long OVER_READ_TIMEOUT_MILLIS = 3_000;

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
    @Autowired
    PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    PaymentGateway gateway;
    @MockitoSpyBean
    CancelCompletion cancelCompletion;
    @MockitoSpyBean
    AttemptResultApplier applier;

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

    private Reply pay(String key, String orderRef) throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[{\"method\":\"CARD\","
                + "\"amount\":" + AMOUNT + "}],\"authToken\":\"mock-approve\"}";
        return send(request("/v1/payments").headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key).POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private Reply cancel(long paymentId, String key) throws Exception {
        return send(request("/v1/payments/" + paymentId + "/cancel").headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.noBody()));
    }

    private Reply get(long paymentId) throws Exception {
        return send(request("/v1/payments/" + paymentId).headers(TestCallers.headers(TestCallers.MEMBER)).GET());
    }

    private Reply opsList(String query) throws Exception {
        return send(request("/v1/ops/recovery-tasks?" + query).header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", OPERATOR).GET());
    }

    private Reply opsRetry(long taskId) throws Exception {
        return send(request("/v1/ops/recovery-tasks/" + taskId + "/retry").header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", OPERATOR).POST(HttpRequest.BodyPublishers.noBody()));
    }

    /** HTTP로 PAID 결제를 만든다. */
    private long paidPayment(String orderRef) throws Exception {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        Reply paid = pay("pay-" + orderRef, orderRef);
        assertThat(paid.status()).isEqualTo(201);
        assertThat(paid.paymentStatus()).isEqualTo("PAID");
        return paid.paymentId();
    }

    private long count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Long.class, args);
    }

    private long cancelEntries() {
        return count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'");
    }

    private String authorizationExtTxId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", String.class, paymentId);
    }

    private String cancelAttemptColumn(long paymentId, String column) {
        return jdbcTemplate.queryForObject("""
                SELECT a.%s FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'CANCEL' ORDER BY a.attempt_no DESC LIMIT 1"""
                .formatted(column), String.class, paymentId);
    }

    private String cancelAttemptStatus(long paymentId) {
        return cancelAttemptColumn(paymentId, "status");
    }

    private long cancelAttemptId(long paymentId) {
        return Long.parseLong(cancelAttemptColumn(paymentId, "id"));
    }

    private String paymentStatus(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId);
    }

    private Map<String, Object> task(long attemptId) {
        return jdbcTemplate.queryForMap("SELECT * FROM recovery_task WHERE attempt_id = ?", attemptId);
    }

    /** 결제사 호출을 요청 전송 전에 한 번 중단시킨다(RestClientException이 아닌 예외). 이후 호출은 실제 메서드다. */
    private AtomicReference<CancellationRequest> abortFirstCancelBeforeSend() {
        AtomicReference<CancellationRequest> original = new AtomicReference<>();
        doAnswer(invocation -> {
            original.set(invocation.getArgument(0));
            throw new IllegalStateException("전송 전 중단 재현");
        }).doCallRealMethod().when(gateway).cancel(any());
        return original;
    }

    private List<Map<String, Object>> mockCancellations(String originalExtTxId) throws Exception {
        try (var connection = mockDbConnection("mockpg");
                var statement = connection.prepareStatement(
                        "SELECT * FROM mock_cancellation WHERE original_ext_tx_id = ? ORDER BY created_at")) {
            statement.setString(1, originalExtTxId);
            try (var rs = statement.executeQuery()) {
                return IntegrationTest.readRows(rs);
            }
        }
    }

    /** T08a: 취소 응답 유실. 결제사는 취소했지만 응답이 늦어 앱은 CANCELING으로 남고, 조회로 확정한다(재취소 없음). */
    @Test
    void t08aCancelResponseLost() throws Exception {
        long paymentId = paidPayment("O-9001");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);

        Reply first = cancel(paymentId, "t08a-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");
        assertThat(cancelEntries()).isZero();
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("UNKNOWN");

        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        Reply recovered = get(paymentId);
        assertThat(recovered.status()).isEqualTo(200);
        assertThat(recovered.paymentStatus()).isEqualTo("CANCELED");
        assertThat(cancelEntries()).isEqualTo(1);
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(task(cancelAttemptId(paymentId)).get("state")).isEqualTo("DONE");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(1);
    }

    /** 취소 TX2가 실패해도 취소 Attempt는 SENDING으로 남고, lease가 지나면 조회만으로 확정한다. */
    @Test
    void cancelTx2FailureRecoveredAfterLease() throws Exception {
        long paymentId = paidPayment("O-9002");
        doThrow(new IllegalStateException("TX2 실패 재현")).doCallRealMethod()
                .when(cancelCompletion).applyResult(org.mockito.ArgumentMatchers.anyLong(), any());

        Reply first = cancel(paymentId, "tx2-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("SENDING");
        assertThat(cancelEntries()).isZero();
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);

        // SENDING 작업의 lease는 생성 시각 + 10초
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(get(paymentId).paymentStatus()).isEqualTo("CANCELED");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(cancelEntries()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelInquireCalls()).isEqualTo(1);
    }

    /** 전송 전 중단: 기한 안에서는 CANCELING 유지, 기한 뒤에야 미처리로 확정되어 PAID로 돌아가고 새 키 취소가 성공한다. */
    @Test
    void cancelNeverSentIsConfirmedNotProcessed() throws Exception {
        long paymentId = paidPayment("O-9003");
        String originalExtTxId = authorizationExtTxId(paymentId);
        AtomicReference<CancellationRequest> original = abortFirstCancelBeforeSend();

        Reply first = cancel(paymentId, "never-sent-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");
        assertThat(original.get()).isNotNull();
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("SENDING");
        assertThat(mockGateway.stats().cancelCalls()).isZero();

        // 기한 안: 결제사에 기록이 없어 NOT_FOUND, 미확정 유지
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("UNKNOWN");
        assertThat(task(cancelAttemptId(paymentId)).get("last_outcome")).isEqualTo("NOT_FOUND");

        // 기한을 넘기면 확정 미처리: Attempt NOT_SENT, 결제는 PAID로 복귀
        testTime.advance(Duration.ofMinutes(5));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("NOT_SENT");
        assertThat(cancelEntries()).isZero();

        // 새 키로 다시 취소하면 성공한다
        Reply retried = cancel(paymentId, "never-sent-key-2");
        assertThat(retried.status()).isEqualTo(200);
        assertThat(retried.paymentStatus()).isEqualTo("CANCELED");
        assertThat(cancelEntries()).isEqualTo(1);

        // 기한이 지난 원 요청이 뒤늦게 도착해도 Mock은 처리하지 않는다
        CancellationRequest late = original.get();
        assertThat(mockGateway.cancelStatus(late.merchantRequestId(), originalExtTxId, late.amount().value(),
                late.requestedAt())).isEqualTo(410);
        assertThat(mockCancellations(originalExtTxId)).filteredOn(row -> "CANCELED".equals(row.get("status")))
                .hasSize(1);
        assertThat(cancelEntries()).isEqualTo(1);
    }

    /** 원거래가 다른 ID로 이미 취소됐다: 앱의 취소는 CANCELING에 머물고, 조회가 반복돼도 PAID로 돌아가지 않는다. */
    @Test
    void conflictNeverReturnsToPaid() throws Exception {
        long paymentId = paidPayment("O-9004");
        assertThat(mockGateway.cancelStatus("OTHER-CANCEL-9004", authorizationExtTxId(paymentId), AMOUNT,
                testTime.now())).isEqualTo(200);

        Reply first = cancel(paymentId, "conflict-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");

        testTime.advance(Duration.ofSeconds(10));
        for (int i = 0; i < 3; i++) {
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
            testTime.advance(Duration.ofMinutes(6));
        }
        // 기한을 넘긴 뒤에도 같다
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(get(paymentId).paymentStatus()).isEqualTo("CANCELING");
        Map<String, Object> task = task(cancelAttemptId(paymentId));
        assertThat(task.get("state")).isEqualTo("PENDING");
        assertThat(task.get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(cancelEntries()).isZero();
    }

    /** H-1: 결제사에서 원거래가 이미 다른 ID로 취소된 상태에서, 우리 요청이 전송 전에 중단돼도 NOT_FOUND_FINAL이 아니라 CONFLICT다. */
    @Test
    void conflictWithNeverSentRequest() throws Exception {
        long paymentId = paidPayment("O-9005");
        assertThat(mockGateway.cancelStatus("OTHER-CANCEL-9005", authorizationExtTxId(paymentId), AMOUNT,
                testTime.now())).isEqualTo(200);
        abortFirstCancelBeforeSend();

        Reply first = cancel(paymentId, "conflict-unsent-key");

        assertThat(first.status()).isEqualTo(202);
        assertThat(first.paymentStatus()).isEqualTo("CANCELING");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("SENDING");
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1); // 직접 보낸 다른 취소 1건뿐이다

        // 유효 기한을 넘긴 뒤 조회한다
        testTime.advance(Duration.ofMinutes(6));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(cancelAttemptStatus(paymentId)).isEqualTo("UNKNOWN");
        assertThat(task(cancelAttemptId(paymentId)).get("last_outcome")).isEqualTo("CANCEL_CONFLICT");
        assertThat(cancelEntries()).isZero();
    }

    /** 반영이 계속 롤백돼 PARKED가 된 취소 작업을 운영자가 원인 제거 뒤 재시도하면 CANCELED로 확정된다. */
    @Test
    void parkedTaskRecoveredByOperatorRetry() throws Exception {
        long paymentId = paidPayment("O-9006");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "DELAY_AFTER_SAVE",
                OVER_READ_TIMEOUT_MILLIS);
        assertThat(cancel(paymentId, "parked-key").status()).isEqualTo(202);
        long attemptId = cancelAttemptId(paymentId);
        long taskId = count("SELECT id FROM recovery_task WHERE attempt_id = ?", attemptId);

        // 결제사는 CANCELED를 알려 주지만 반영이 계속 롤백되게 한다(원인 주입).
        // 실제 메서드를 먼저 실행해 원장 INSERT까지 끝낸 뒤 같은 트랜잭션에서 실패시킨다.
        // 스텁 등록은 TransactionTemplate 안에서 한다: AttemptResultApplier가 MANDATORY 프록시라 등록 중 호출도 트랜잭션을 요구한다
        List<Long> cancelEntriesSeenInsideTx = new CopyOnWriteArrayList<>();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> doAnswer(invocation -> {
            invocation.callRealMethod();
            // JdbcTemplate은 진행 중인 JPA 트랜잭션의 연결을 쓰므로 방금 flush된 INSERT가 보인다
            cancelEntriesSeenInsideTx.add(count("""
                    SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                    WHERE l.payment_id = ? AND e.action = 'CANCEL'""", paymentId));
            throw new IllegalStateException("apply-boom");
        }).when(applier).cancel(any(), any(), any(PaymentAttempt.class), any(), any(Instant.class)));

        testTime.advance(Duration.ofSeconds(10));
        String[] expectedTaskStates = {"PENDING", "PENDING", "PARKED"};
        for (int i = 0; i < 3; i++) {
            assertThat(worker.runOnce(OWNER)).isEqualTo(1);
            // 롤백 뒤 DB를 다시 읽어 확인한다: 상태 전이와 원장이 모두 되돌려졌다
            assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ?",
                    String.class, paymentId)).isEqualTo("CANCELING");
            assertThat(cancelAttemptStatus(paymentId)).isEqualTo("UNKNOWN");
            assertThat(count("""
                    SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id
                    WHERE l.payment_id = ? AND e.action = 'CANCEL'""", paymentId)).isZero();
            Map<String, Object> row = task(attemptId);
            assertThat(row.get("apply_failure_count")).isEqualTo(i + 1);
            assertThat(row.get("state")).isEqualTo(expectedTaskStates[i]);
            if (i < 2) {
                testTime.set(Instant.parse(jdbcTemplate.queryForObject(
                        "SELECT DATE_FORMAT(next_run_at, '%Y-%m-%dT%H:%i:%sZ') FROM recovery_task WHERE id = ?",
                        String.class, taskId)));
            }
        }
        // 매회 트랜잭션 안에서는 원장이 실제로 저장돼 있었다(롤백이 없었다면 밖에서도 보였을 값)
        assertThat(cancelEntriesSeenInsideTx).containsExactly(1L, 1L, 1L);

        Map<String, Object> parked = task(attemptId);
        assertThat(parked.get("state")).isEqualTo("PARKED");
        assertThat(parked.get("apply_failure_count")).isEqualTo(3);
        assertThat(parked.get("last_failure")).isEqualTo("APPLY_ROLLBACK");
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(cancelEntries()).isZero();

        // 격리된 작업은 더 선점되지 않는다
        testTime.advance(Duration.ofHours(1));
        assertThat(worker.runOnce(OWNER)).isZero();

        // 운영 목록에서 격리 작업이 보인다
        Reply listed = opsList("state=PARKED&type=INQUIRE_CANCELLATION");
        assertThat(listed.status()).isEqualTo(200);
        assertThat(listed.json().get("items")).hasSize(1);
        assertThat(listed.json().get("items").get(0).get("taskId").longValue()).isEqualTo(taskId);

        // 원인 제거 뒤 운영자가 재시도하고 작업자가 확정한다
        reset(applier);
        Reply retried = opsRetry(taskId);
        assertThat(retried.status()).isEqualTo(200);
        assertThat(retried.json().get("state").stringValue()).isEqualTo("PENDING");
        Map<String, Object> audit = jdbcTemplate.queryForMap("SELECT * FROM ops_audit_log");
        assertThat(audit.get("operator_id")).isEqualTo(OPERATOR);
        assertThat(audit.get("action")).isEqualTo("RETRY_RECOVERY_TASK");
        assertThat(audit.get("target_id")).isEqualTo(taskId);
        assertThat(audit.get("before_state")).isEqualTo("PARKED");
        assertThat(audit.get("after_state")).isEqualTo("PENDING");

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(get(paymentId).paymentStatus()).isEqualTo("CANCELED");
        assertThat(task(attemptId).get("state")).isEqualTo("DONE");
        assertThat(cancelEntries()).isEqualTo(1);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
    }
}
