package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;

import com.paymentlab.gateway.port.AuthorizationRequest;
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
import java.util.concurrent.atomic.AtomicReference;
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
            return json.get("paymentId").longValue();
        }

        String paymentStatus() {
            return json.get("status").stringValue();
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

        Reply recovered = get(first.paymentId());
        assertThat(recovered.status()).isEqualTo(200);
        assertThat(recovered.paymentStatus()).isEqualTo("PAID");
        assertThat(count("payment_entry")).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().inquireCalls()).isEqualTo(1);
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
        assertThat(attemptStatus(first.paymentId())).isEqualTo("SENDING");
        assertThat(taskColumn(first.paymentId(), "state")).isEqualTo("PENDING");
        assertThat(count("payment_entry")).isZero();

        // SENDING 작업의 lease는 생성 시각 + 10초
        testTime.advance(Duration.ofSeconds(10));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        Reply recovered = get(first.paymentId());
        assertThat(recovered.paymentStatus()).isEqualTo("PAID");
        assertThat(count("payment_entry")).isEqualTo(1);
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        assertThat(mockGateway.stats().approvedCount()).isEqualTo(1);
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
        assertThat(mockRowCount(original.get().merchantRequestId())).isZero();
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
    }

    /** Mock DB(mockpg)의 승인 기록 수. 앱 데이터소스와 같은 MySQL의 root로 읽는다. */
    private long mockRowCount(String requestId) throws Exception {
        String url = MYSQL.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/mockpg$1");
        try (var connection = java.sql.DriverManager.getConnection(url, "root", MYSQL.getPassword());
                var statement = connection.prepareStatement(
                        "SELECT COUNT(*) FROM mock_authorization WHERE request_id = ?")) {
            statement.setString(1, requestId);
            try (var rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
