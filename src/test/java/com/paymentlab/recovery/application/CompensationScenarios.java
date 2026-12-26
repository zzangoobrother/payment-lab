package com.paymentlab.recovery.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.infrastructure.RecoveryTaskRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 보상 취소 작업자 테스트의 공통 도우미. 시작 상태는 Task 9와 같이 카드 승인 직후 예약을 SQL로 일관되게 해제해
 * 만든다(카드 APPROVED → 결제 RECOVERING, SEND_COMPENSATION_CANCEL 작업 PENDING).
 */
abstract class CompensationScenarios extends RecoveryScenarios {

    protected static final String OWNER = "worker-a";
    protected static final String SEND = "SEND_COMPENSATION_CANCEL";
    protected static final String INQUIRE = "INQUIRE_CANCELLATION";
    protected static final long MEMBER_ID = 1L;
    protected static final long TOTAL = 100_000;
    protected static final long CARD = 80_000;
    protected static final long POINT = 20_000;

    @Autowired
    protected RecoveryWorker worker;
    @MockitoSpyBean
    protected RecoveryTaskRepository tasks;

    /** 보상을 시작한 직후의 상태. points는 이후 어떤 단계에서도 바뀌면 안 된다. */
    protected record Started(long paymentId, long attemptId, String requestId, PointInvariants.Snapshot points) {
    }

    protected Started startCompensation(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, TOTAL);
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofDays(30)));
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED' WHERE member_id = ?", MEMBER_ID);
            jdbcTemplate.update("UPDATE point_account SET reserved = reserved - ? WHERE member_id = ?", POINT,
                    MEMBER_ID);
            jdbcTemplate.update("UPDATE point_lot SET reserved = reserved - ? WHERE member_id = ?", POINT, MEMBER_ID);
            return result;
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER,
                "K-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(CARD)),
                        new LegSpec(PaymentMethod.POINT, Money.won(POINT))),
                "mock-approve")).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("RECOVERING");
        long attemptId = cancelAttemptIds().getFirst();
        return new Started(paymentId, attemptId, requestId(attemptId),
                PointInvariants.snapshot(jdbcTemplate, MEMBER_ID));
    }

    protected List<Long> cancelAttemptIds() {
        return jdbcTemplate.queryForList(
                "SELECT id FROM payment_attempt WHERE operation = 'CANCEL' ORDER BY attempt_no", Long.class);
    }

    protected String requestId(long attemptId) {
        return jdbcTemplate.queryForObject("SELECT merchant_request_id FROM payment_attempt WHERE id = ?",
                String.class, attemptId);
    }

    protected String cardLegStatus() {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE method = 'CARD'", String.class);
    }

    protected Map<String, Object> task(long attemptId, String taskType) {
        return jdbcTemplate.queryForMap("SELECT * FROM recovery_task WHERE attempt_id = ? AND task_type = ?",
                attemptId, taskType);
    }

    protected long taskCount(String taskType) {
        return count("SELECT COUNT(*) FROM recovery_task WHERE task_type = ?", taskType);
    }

    protected Instant instant(Map<String, Object> row, String column) {
        return ((LocalDateTime) row.get(column)).toInstant(ZoneOffset.UTC);
    }

    protected long cancelEntries() {
        return count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'");
    }

    /** 결제사 DB의 요청 ID별 취소 판정 행(실제 취소 효과). HTTP 호출 수와 구분한다. */
    protected List<Map<String, Object>> mockCancellations(String requestId) throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                PreparedStatement statement = connection
                        .prepareStatement("SELECT status FROM mock_cancellation WHERE cancel_request_id = ?")) {
            statement.setString(1, requestId);
            return readRows(statement.executeQuery());
        }
    }

    protected static long lines(String text, String needle) {
        return text.lines().filter(line -> line.contains(needle)).count();
    }

    protected void assertPointRowsUnchanged(Started started) {
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(started.points());
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action <> 'EARN'")).isZero();
    }

    /** 보상 취소가 확정된 끝 상태. */
    protected void assertCompensated(Started started, long attemptId) {
        assertThat(paymentStatus(started.paymentId())).isEqualTo("FAILED");
        assertThat(cardLegStatus()).isEqualTo("CANCELED");
        assertThat(attemptStatus(attemptId)).isEqualTo("SUCCEEDED");
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'")).isEqualTo(1);
        assertThat(cancelEntries()).isEqualTo(1);
        assertPointRowsUnchanged(started);
    }
}
