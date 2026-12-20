package com.paymentlab.support;

import static org.mockito.Mockito.doReturn;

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
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 복구 테스트 공통 도우미. 스파이 구성을 한 곳에 모아 복구 통합 테스트들이 같은 컨텍스트를 공유하게 한다.
 * 결제는 TX1만 실행해 SENDING 상태로 만들고(결제사 호출 전 중단 재현), 필요하면 결제사에 승인을 직접 남긴다.
 */
public abstract class RecoveryScenarios extends IntegrationTest {

    protected static final long AMOUNT = 80_000;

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

    /** TX1로 만든 SENDING 결제. */
    public record Sending(long paymentId, long attemptId, PreparedPayment prepared) {
    }

    protected static PayCommand command(String key, String orderRef, long amount, String token) {
        return new PayCommand(key, orderRef, Channel.ONLINE,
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
