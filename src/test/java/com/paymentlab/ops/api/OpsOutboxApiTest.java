package com.paymentlab.ops.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.ops.infrastructure.OpsAuditLogRepository;
import com.paymentlab.outbox.OutboxScenarios;
import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.application.OutboxSender.RunResult;
import com.paymentlab.outbox.infrastructure.OutboxStore;
import com.paymentlab.support.FakeOrderService;
import com.paymentlab.support.LockWaits;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** 격리되거나 보낸 결제 이벤트의 재전송 운영 API(Phase 6c 설계 5.8). O 번호는 설계 6.1의 검증 표다. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"payment.outbox.order-service-token=test-event-token",
        "payment.outbox.sender-enabled=false"})
class OpsOutboxApiTest extends OutboxScenarios {

    private static final FakeOrderService ORDER_SERVICE = new FakeOrderService();
    private static final String OPERATOR = "op-kim_1";

    @DynamicPropertySource
    static void orderService(DynamicPropertyRegistry registry) {
        registry.add("payment.outbox.order-service-url", ORDER_SERVICE::url);
    }

    @AfterAll
    static void closeOrderService() {
        ORDER_SERVICE.close();
    }

    @Autowired
    MockMvc mockMvc;
    @Autowired
    OutboxSender sender;
    @Autowired
    OutboxStore store;
    @Autowired
    DataSource dataSource;
    @MockitoSpyBean
    OpsAuditLogRepository auditLogs;

    @BeforeEach
    void resetOrderService() {
        ORDER_SERVICE.reset();
    }

    private ResultActions retry(Object id) throws Exception {
        return mockMvc.perform(post("/v1/ops/outbox-events/" + id + "/retry")
                .header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", OPERATOR));
    }

    private void parkEvent(long id) {
        jdbcTemplate.update("UPDATE outbox_event SET state = 'PARKED', attempt_count = 3, last_result = 'HTTP_422'"
                + " WHERE id = ?", id);
    }

    private void markSentDirectly(long id) {
        jdbcTemplate.update("UPDATE outbox_event SET state = 'SENT', attempt_count = 1, sent_at = ? WHERE id = ?",
                utc(testTime.now()), id);
    }

    private List<Map<String, Object>> audits() {
        return jdbcTemplate.queryForList("SELECT operator_id, action, target_type, target_id, before_state,"
                + " after_state, created_at FROM ops_audit_log ORDER BY id");
    }

    private void drain() {
        for (int i = 0; i < 100; i++) {
            if (sender.runOnce() == RunResult.IDLE) {
                return;
            }
        }
        throw new AssertionError("100바퀴 안에 끝나지 않았습니다");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PARKED", "SENT"})
    void parkedAndSentEventsAreRequeued(String before) throws Exception {
        long id = insertPaidEvent(1);
        if (before.equals("PARKED")) {
            parkEvent(id);
        } else {
            markSentDirectly(id);
        }
        // 남아 있던 선점도 지운다
        jdbcTemplate.update("UPDATE outbox_event SET lease_owner = 'old', lease_until = ? WHERE id = ?",
                utc(testTime.now().plusSeconds(30)), id);
        Instant createdAt = testTime.now();
        testTime.advance(Duration.ofMinutes(5).plusNanos(1_700));
        Instant now = createdAt.plus(Duration.ofMinutes(5)).plusNanos(1_000);

        retry(id).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.eventId").value("E-1-1"))
                .andExpect(jsonPath("$.paymentId").value(1))
                .andExpect(jsonPath("$.sequence").value(1))
                .andExpect(jsonPath("$.type").value("PAYMENT_PAID"))
                .andExpect(jsonPath("$.state").value("PENDING"))
                .andExpect(jsonPath("$.attemptCount").value(0))
                .andExpect(jsonPath("$.lastResult").value(before.equals("PARKED") ? "HTTP_422" : null))
                .andExpect(jsonPath("$.createdAt").value(createdAt.toString()))
                .andExpect(jsonPath("$.sentAt").value((Object) null))
                .andExpect(jsonPath("$.payload").doesNotExist());

        assertThat(row(id)).containsEntry("state", "PENDING").containsEntry("attempt_count", 0)
                .containsEntry("next_attempt_at", utc(now));
        assertThat(row(id).get("lease_owner")).isNull();
        assertThat(row(id).get("lease_until")).isNull();
        assertThat(row(id).get("sent_at")).isNull();
        assertThat(audits()).containsExactly(Map.of("operator_id", OPERATOR, "action", "RETRY_OUTBOX_EVENT",
                "target_type", "OUTBOX_EVENT", "target_id", id, "before_state", before, "after_state", "PENDING",
                "created_at", utc(now)));
    }

    @Test
    void unknownIdIsNotFound() throws Exception {
        retry(999_999).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("OUTBOX_EVENT_NOT_FOUND"));
        retry("abc").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        assertThat(audits()).isEmpty();
    }

    @Test
    void pendingEventIsConflict() throws Exception {
        long id = insertPaidEvent(1);
        store.claim("owner", testTime.now(), Duration.ofSeconds(30), 10);
        var before = row(id);

        retry(id).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("OUTBOX_EVENT_PENDING"));

        assertThat(row(id)).isEqualTo(before);
        assertThat(audits()).isEmpty();
    }

    @Test
    void secretIsRequired() throws Exception {
        long id = insertPaidEvent(1);
        parkEvent(id);

        mockMvc.perform(post("/v1/ops/outbox-events/" + id + "/retry").header("X-Operator-Id", OPERATOR))
                .andExpect(status().isUnauthorized());

        assertThat(row(id)).containsEntry("state", "PARKED");
        assertThat(audits()).isEmpty();
    }

    @Test
    void auditFailureRollsBackTheRequeue() {
        long id = insertPaidEvent(1);
        parkEvent(id);
        var before = row(id);
        doThrow(new IllegalStateException("감사 로그 실패 재현")).when(auditLogs).save(any());

        assertThatThrownBy(() -> retry(id)).hasMessageContaining("감사 로그 실패 재현");

        assertThat(row(id)).isEqualTo(before);
    }

    /** 재전송한 이벤트의 첫 실패는 옛 횟수와 상관없이 1초 뒤에 다시 보낸다. */
    @Test
    void backoffRestartsAfterRetry() throws Exception {
        long id = insertPaidEvent(1);
        parkEvent(id);
        retry(id).andExpect(status().isOk());
        ORDER_SERVICE.respondWith(500);

        sender.runOnce();

        assertThat(row(id)).containsEntry("attempt_count", 1)
                .containsEntry("next_attempt_at", utc(testTime.now().plusSeconds(1)));
    }

    /** O-8: 격리된 앞 이벤트를 다시 보내면 뒤 이벤트까지 순서대로 나간다. */
    @Test
    void retriedParkedEventReleasesTheNextOnes() throws Exception {
        long first = insertPaidEvent(1);
        long second = insertEvent(1, 2);
        parkEvent(first);
        drain();
        assertThat(ORDER_SERVICE.received()).isEmpty();

        retry(first).andExpect(status().isOk());
        drain();

        assertThat(ORDER_SERVICE.received()).extracting(FakeOrderService.Received::body)
                .containsExactly(payload(1, 1), payload(1, 2));
        assertThat(row(first)).containsEntry("state", "SENT");
        assertThat(row(second)).containsEntry("state", "SENT");
    }

    /** O-7b: SENT를 다시 보내기로 한 뒤 도착한 옛 작업자의 성공은 무시하고 실제로 다시 보낸다. */
    @Test
    void lateSuccessAfterRetryIsIgnored() throws Exception {
        long id = insertPaidEvent(1);
        store.claim("old", testTime.now(), Duration.ofSeconds(30), 10);
        testTime.advance(Duration.ofSeconds(31));
        drain();
        assertThat(row(id)).containsEntry("state", "SENT");

        retry(id).andExpect(status().isOk());

        assertThat(store.markSent(id, "old", testTime.now())).isZero();
        assertThat(row(id)).containsEntry("state", "PENDING");
        drain();
        assertThat(row(id)).containsEntry("state", "SENT");
        assertThat(ORDER_SERVICE.received()).hasSize(2);
    }

    /** 두 운영자가 동시에 눌러도 한 번만 바뀌고 감사 로그는 한 행이다. */
    @Test
    void concurrentRetriesChangeTheEventOnce() throws Exception {
        long id = insertPaidEvent(1);
        parkEvent(id);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection other = dataSource.getConnection()) {
            other.setAutoCommit(false);
            List<Future<Integer>> futures;
            try (PreparedStatement lock = other
                    .prepareStatement("SELECT id FROM outbox_event WHERE id = ? FOR UPDATE")) {
                lock.setLong(1, id);
                lock.executeQuery().close();
                futures = List.of(executor.submit(() -> retry(id).andReturn().getResponse().getStatus()),
                        executor.submit(() -> retry(id).andReturn().getResponse().getStatus()));
                // 두 요청이 모두 행 앞에서 기다리게 한 뒤 푼다
                LockWaits.await("outbox_event", 2);
            } finally {
                other.rollback();
                other.setAutoCommit(true);
            }

            assertThat(List.of(futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        } finally {
            executor.shutdownNow();
        }
        assertThat(audits()).hasSize(1);
    }
}
