package com.paymentlab.support;

import static org.mockito.Mockito.doReturn;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.AttemptResultApplier;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentPreparation;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.recovery.application.RecoveryClaimer;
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
    @Autowired
    protected PaymentPreparation preparation;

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
