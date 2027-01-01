package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.application.PaymentPreparation;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.application.RecoveryClaimer;
import com.paymentlab.recovery.application.RecoveryFailureRecorder;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 복구·정산 테스트 공통 도우미. 스파이 구성을 한 곳에 모아 복구 통합 테스트들이 같은 컨텍스트를 공유하게 한다.
 * 결제는 TX1만 실행해 SENDING 상태로 만들고(결제사 호출 전 중단 재현), 필요하면 결제사에 승인을 직접 남긴다.
 */
public abstract class RecoveryScenarios extends IntegrationTest {

    protected static final long AMOUNT = 80_000;
    /** TestOrders가 만드는 주문의 회원. */
    private static final long ORDER_MEMBER_ID = 1L;
    private static final String SCENARIO_WORKER_OWNER = "scenario-worker";

    @MockitoSpyBean
    protected PaymentGateway gateway;
    @MockitoSpyBean
    protected AttemptResultApplier applier;
    @MockitoSpyBean
    protected RecoveryClaimer claimer;
    @MockitoSpyBean
    protected RecoveryFailureRecorder failureRecorder;
    @Autowired
    protected PaymentPreparation preparation;
    @Autowired
    protected PaymentService paymentService;
    @Autowired
    private RecoveryWorker scenarioWorker;

    /** TX1로 만든 SENDING 결제. */
    public record Sending(long paymentId, long attemptId, PreparedPayment prepared) {
    }

    protected static PayCommand command(String key, String orderRef, long amount, String token) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(amount))), token);
    }

    protected Sending prepareSending(String orderRef, String token) {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        PreparedPayment prepared = preparation.prepareAndClaim(command("K-" + orderRef, orderRef, AMOUNT, token));
        return new Sending(prepared.paymentId(), prepared.attemptId(), prepared);
    }

    /** 주문을 만들고 승인 토큰으로 결제를 끝까지 진행해 PAID 결제 하나를 만든다. */
    protected long paidPayment(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, AMOUNT, "mock-approve"))
                .view().paymentId();
        if (!"PAID".equals(paymentStatus(paymentId))) {
            throw new IllegalStateException("PAID 결제를 만들지 못했습니다: " + paymentStatus(paymentId));
        }
        return paymentId;
    }

    /** 결제의 승인 Attempt가 받은 결제사 거래 ID. Mock의 취소 장애는 이 값을 키로 예약한다. */
    protected String authorizationExtTxId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", String.class, paymentId);
    }

    /** 결제사에 승인 요청을 보내 Mock에 승인 기록을 남긴다(앱은 응답을 반영하지 않은 상태를 재현). */
    protected GatewayResult authorizeAtGateway(Sending sending) {
        return gateway.authorize(sending.prepared().request());
    }

    protected void stubInquiry(InquiryResult result) {
        doReturn(result).when(gateway).inquire(org.mockito.ArgumentMatchers.any());
    }

    /** 결제의 해당 동작(AUTHORIZE, CANCEL) 시도가 결제사에 보낸 요청 ID. */
    protected String requestId(long paymentId, String operation) {
        return jdbcTemplate.queryForObject("""
                SELECT a.merchant_request_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = ?""", String.class, paymentId, operation);
    }

    /** 결제사는 승인했지만 응답이 유실돼 시도가 UNKNOWN으로 남은 결제. */
    protected long payWithLostResponse(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, AMOUNT);
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("응답 유실");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(command("PAY-" + orderRef, orderRef, AMOUNT, "mock-approve"))
                .view().paymentId();
        reset(gateway);
        assertThat(jdbcTemplate.queryForObject("""
                SELECT a.status FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ?""", String.class, paymentId)).isEqualTo("UNKNOWN");
        return paymentId;
    }

    /**
     * 조회 시점에만 Mock의 승인 기록이 없게 해 시도를 NOT_SENT로 확정시키고 기록을 되돌린다(2a의 기록 유실).
     * 승인 유효 기한이 지나도록 시계를 옮긴 뒤 부른다.
     */
    protected void failByLosingProviderRecord(long paymentId) throws SQLException {
        String requestId = requestId(paymentId, "AUTHORIZE");
        try (Connection connection = mockDbConnection("mockpg")) {
            execute(connection, "CREATE TEMPORARY TABLE lost_record AS"
                    + " SELECT * FROM mock_authorization WHERE request_id = ?", requestId);
            execute(connection, "DELETE FROM mock_authorization WHERE request_id = ?", requestId);
            scenarioWorker.runOnce(SCENARIO_WORKER_OWNER);
            // 조회에 답하며 남긴 확정 미처리 기록을 지우고 원래 승인 기록을 되돌린다
            execute(connection, "DELETE FROM mock_authorization WHERE request_id = ?", requestId);
            execute(connection, "INSERT INTO mock_authorization SELECT * FROM lost_record");
        }
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
    }

    private static void execute(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }

    /**
     * 복합결제(카드 80,000 + 포인트 20,000)의 카드 승인 직후 포인트 예약을 SQL로 일관되게 해제해 보상 취소를
     * 일으키고 작업자로 끝낸다. 포인트는 호출 전에 적립해 둔다.
     */
    protected long compensatedPayment(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, 100_000);
        return compensateExistingOrder(orderRef);
    }

    /** {@link #compensatedPayment}의 흐름을 이미 만든 100,000원 주문에 돌린다. */
    protected long compensateExistingOrder(String orderRef) {
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            jdbcTemplate.update("UPDATE point_reservation SET status = 'RELEASED'"
                    + " WHERE member_id = ? AND status = 'HELD'", ORDER_MEMBER_ID);
            jdbcTemplate.update("UPDATE point_account SET reserved = reserved - 20000 WHERE member_id = ?",
                    ORDER_MEMBER_ID);
            jdbcTemplate.update("UPDATE point_lot SET reserved = 0 WHERE member_id = ?", ORDER_MEMBER_ID);
            return result;
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER,
                "PAY-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT)),
                        new LegSpec(PaymentMethod.POINT, Money.won(20_000))),
                "mock-approve")).view().paymentId();
        reset(gateway);
        assertThat(paymentStatus(paymentId)).isEqualTo("RECOVERING");
        assertThat(scenarioWorker.runOnce(SCENARIO_WORKER_OWNER)).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        return paymentId;
    }

    protected Map<String, Object> taskRow(long attemptId) {
        return jdbcTemplate.queryForMap("SELECT * FROM recovery_task WHERE attempt_id = ?", attemptId);
    }

    protected long count(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, Long.class, args);
    }

    protected String paymentStatus(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId);
    }

    protected String attemptStatus(long attemptId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_attempt WHERE id = ?", String.class,
                attemptId);
    }

    protected String legStatus(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ?", String.class,
                paymentId);
    }
}
