package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.DeadGateway;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestRoutePolicies.Rule;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 단일 후보(DEAD, 닫힌 포트)에서 연결 실패가 "보내지 않음"으로 확정되는지 검증한다. */
class PaymentNotSentTest extends IntegrationTest {

    @DynamicPropertySource
    static void deadProvider(DynamicPropertyRegistry registry) {
        DeadGateway.registerProvider(registry);
    }

    @Autowired
    PaymentService paymentService;
    @Autowired
    RecoveryWorker worker;
    @MockitoSpyBean
    PaymentGateway gateway;

    @BeforeEach
    void routeToDeadOnly() {
        routePolicies.activate("test-dead-only", List.of(Rule.of("*", "*", DeadGateway.PROVIDER)));
    }

    @AfterEach
    void restorePolicy() {
        routePolicies.restoreSeed();
    }

    @Test
    void notSentClosesInquiryTaskInSameTransaction() {
        testOrders.create("O-NS", Channel.ONLINE, 80_000);

        PayOutcome outcome = paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-NS", "O-NS", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(80_000))), "mock-approve"));

        long paymentId = outcome.view().paymentId();
        assertThat(status("SELECT status FROM payment WHERE id = ?", paymentId)).isEqualTo("FAILED");
        assertThat(status("SELECT status FROM payment_leg WHERE payment_id = ?", paymentId)).isEqualTo("FAILED");
        assertThat(status("SELECT a.status FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id "
                + "WHERE l.payment_id = ?", paymentId)).isEqualTo("NOT_SENT");
        assertThat(status("SELECT a.not_sent_reason FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id "
                + "WHERE l.payment_id = ?", paymentId)).isEqualTo("CONNECT_FAILED");
        assertThat(status("SELECT t.state FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id "
                + "JOIN payment_leg l ON l.id = a.leg_id WHERE l.payment_id = ?", paymentId)).isEqualTo("DONE");

        // lease 뒤로 시계를 옮겨도 FAILED 결제는 복구 대상이 아니다
        testTime.advance(Duration.ofMinutes(10));
        int processed = worker.runOnce("worker-ns");

        assertThat(processed).isZero();
        verify(gateway, never()).inquire(any());
        assertThat(status("SELECT status FROM payment WHERE id = ?", paymentId)).isEqualTo("FAILED");
    }

    private String status(String sql, Object... args) {
        return jdbcTemplate.queryForObject(sql, String.class, args);
    }
}
