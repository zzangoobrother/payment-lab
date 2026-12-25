package com.paymentlab.acceptance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.TestCallers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Phase 3 인수 테스트(T06·T07·T08b). T06·T07은 MockMvc로, T08b·P-5는 실제 HTTP로 API를 호출한다.
 * 작업자는 runOnce를 직접 부른다. 모든 시나리오는 I-04 검사로 끝난다.
 */
@AutoConfigureMockMvc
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
    @Autowired
    MockMvc mockMvc;
    /** 예약은 계정 행 잠금 조회로 시작하므로, 이 조회를 가로채 두 TX1을 겹치게 한다. */
    @MockitoSpyBean
    PointAccountRepository accounts;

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
        Reply reply = send(request("/v1/payments").headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "pay-" + orderRef).POST(HttpRequest.BodyPublishers.ofString(json)));
        assertThat(reply.status()).isEqualTo(201);
        assertThat(reply.paymentStatus()).isEqualTo("PAID");
        return reply.json().get("paymentId").longValue();
    }

    private Reply cancel(long paymentId, String key) throws Exception {
        return send(request("/v1/payments/" + paymentId + "/cancel").headers(TestCallers.headers(TestCallers.MEMBER))
                .header("Idempotency-Key", key)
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

    private Reply payViaMockMvc(String orderRef, String legs, String extra) throws Exception {
        String json = "{\"orderRef\":\"" + orderRef + "\",\"channel\":\"ONLINE\",\"legs\":[" + legs + "]" + extra
                + "}";
        MockHttpServletResponse response = mockMvc.perform(post("/v1/payments").with(TestCallers.as(TestCallers.MEMBER))
                .header("Idempotency-Key", "pay-" + orderRef)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json))
                .andReturn().getResponse();
        return new Reply(response.getStatus(),
                jsonMapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)));
    }

    /** 처음 두 예약을 계정 잠금 직전에 서로 기다리게 한다. 반환값은 계정 잠금 조회 횟수다. */
    private AtomicInteger gateReservations() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger entries = new AtomicInteger();
        // 저장소 프록시의 스파이는 실제 객체에 위임하는 기본 응답을 쓰므로 callRealMethod를 부를 수 없다
        var delegate = mockingDetails(accounts).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            if (entries.incrementAndGet() <= 2) {
                barrier.await(5, TimeUnit.SECONDS);
            }
            return delegate.answer(invocation);
        }).when(accounts).findForUpdate(anyLong());
        return entries;
    }

    /** T06: 잔액 10,000P에 8,000P 포인트 단독 결제 2건이 겹쳐도 하나만 성공하고 사용 가능 잔액은 음수가 되지 않는다. */
    @Test
    void t06ConcurrentPointUseKeepsAvailableNonNegative() throws Exception {
        earn(10_000);
        testOrders.create("O-T06-1", Channel.ONLINE, 8_000);
        testOrders.create("O-T06-2", Channel.ONLINE, 8_000);
        AtomicInteger entries = gateReservations();

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Reply> replies = new ArrayList<>();
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            for (String orderRef : List.of("O-T06-1", "O-T06-2")) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return payViaMockMvc(orderRef, "{\"method\":\"POINT\",\"amount\":8000}", "");
                }));
            }
            start.countDown();
            for (Future<Reply> future : futures) {
                replies.add(future.get(5, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        // 예약 2회(겹침) 뒤 성공한 쪽의 확정이 계정을 한 번 더 잠근다
        assertThat(entries.get()).isEqualTo(3);
        assertThat(replies).extracting(Reply::status).containsExactlyInAnyOrder(201, 422);
        assertThat(replies).filteredOn(reply -> reply.status() == 201).singleElement()
                .satisfies(reply -> assertThat(reply.paymentStatus()).isEqualTo("PAID"));
        assertThat(replies).filteredOn(reply -> reply.status() == 422).singleElement()
                .satisfies(reply -> assertThat(reply.json().get("code").stringValue())
                        .isEqualTo("INSUFFICIENT_POINTS"));
        assertThat(count("SELECT COUNT(*) FROM payment")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isEqualTo(1);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals().available()).isEqualTo(2_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** T07: 포인트를 예약한 뒤 카드가 거절되면 예약을 해제하고 USE 원장을 남기지 않는다. */
    @Test
    void t07CardDeclineAfterReservationLeavesNoUse() throws Exception {
        earn(30_000);
        testOrders.create("O-T07", Channel.ONLINE, 100_000);

        Reply reply = payViaMockMvc("O-T07",
                "{\"method\":\"CARD\",\"amount\":80000},{\"method\":\"POINT\",\"amount\":20000}",
                ",\"authToken\":\"mock-decline\"");

        assertThat(reply.status()).isEqualTo(201);
        assertThat(reply.paymentStatus()).isEqualTo("FAILED");
        assertThat(mockGateway.stats().authorizeCalls()).isEqualTo(1);
        // 미전송(NOT_SENT)이 아니라 결제사 거절 경로로 실패했다
        assertThat(jdbcTemplate.queryForList(
                "SELECT status FROM payment_attempt WHERE operation = 'AUTHORIZE'", String.class))
                .containsExactly("REJECTED");
        // HELD에서만 RELEASED가 되므로, 예약이 만들어진 뒤 해제됐다는 뜻이다
        assertThat(count("SELECT COUNT(*) FROM point_reservation WHERE status = 'RELEASED' AND amount = 20000"))
                .isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_leg WHERE status = 'FAILED'")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        PointInvariants.Totals totals = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals();
        assertThat(totals.balance()).isEqualTo(30_000);
        assertThat(totals.available()).isEqualTo(30_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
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
