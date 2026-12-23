package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * 복합결제·포인트 단독 결제 TX1(설계 5.3). 카드 결과의 포인트 반영은 아직 없으므로
 * 복합결제는 카드 결과를 Unknown으로 고정해 비최종(예약 HELD) 상태까지만 확인한다.
 */
class PointPaymentTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;

    private long earn(long amount) {
        return testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    private static PayCommand pointOnly(String key, String orderRef, long amount) {
        return new PayCommand(key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(amount))), null);
    }

    private static PayCommand composite(String key, String orderRef, long card, long point) {
        return new PayCommand(key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(card)),
                        new LegSpec(PaymentMethod.POINT, Money.won(point))), "mock-approve");
    }

    private void cardResultIsUnknown() {
        doReturn(new GatewayResult.Unknown("test")).when(gateway).authorize(any());
    }

    /** 성공하면 PayOutcome, 결제 오류면 그 코드 이름. 다른 예외는 그대로 던진다. */
    private Object payOrCode(PayCommand command) {
        try {
            return paymentService.pay(command);
        } catch (PaymentException e) {
            return e.code().name();
        }
    }

    private List<Object> payConcurrently(PayCommand first, PayCommand second) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (PayCommand command : List.of(first, second)) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return payOrCode(command);
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    private void assertNoPaymentRows() {
        for (String table : List.of("payment", "payment_leg", "payment_attempt", "recovery_task", "payment_entry",
                "idempotency_request", "point_reservation", "point_reservation_lot")) {
            assertThat(count("SELECT COUNT(*) FROM " + table)).as(table).isZero();
        }
        assertThat(count("SELECT COUNT(*) FROM orders WHERE active_payment_id IS NOT NULL")).isZero();
    }

    private void assertAccount(long balance, long reserved) {
        PointInvariants.Totals totals = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals();
        assertThat(totals.balance()).isEqualTo(balance);
        assertThat(totals.reserved()).isEqualTo(reserved);
    }

    @Test
    void pointOnlyPaymentIsPaidInOneTransaction() {
        testOrders.create("O-P1", Channel.ONLINE, 8_000);
        earn(10_000);

        PayOutcome outcome = paymentService.pay(pointOnly("K-1", "O-P1", 8_000));

        long paymentId = outcome.view().paymentId();
        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(legStatus(paymentId)).isEqualTo("APPROVED");
        verify(gateway, never()).authorize(any());
        assertThat(mockGateway.stats().authorizeCalls()).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_attempt")).isZero();
        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isZero();
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE' AND amount = 8000"
                + " AND attempt_id IS NULL")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM point_reservation WHERE status = 'CONFIRMED'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM orders WHERE active_payment_id = ?", paymentId)).isEqualTo(1);
        assertAccount(2_000, 0);

        PayOutcome replay = paymentService.pay(pointOnly("K-1", "O-P1", 8_000));
        assertThat(replay.created()).isFalse();
        assertThat(replay.view().paymentId()).isEqualTo(paymentId);
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void compositePaymentReservesBeforeCardCall() {
        testOrders.create("O-C1", Channel.ONLINE, AMOUNT);
        earn(30_000);
        cardResultIsUnknown();

        PayOutcome outcome = paymentService.pay(composite("K-1", "O-C1", 60_000, 20_000));

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(outcome.view().legs()).extracting(leg -> leg.method())
                .containsExactly(PaymentMethod.CARD, PaymentMethod.POINT);
        assertThat(count("SELECT COUNT(*) FROM point_reservation WHERE status = 'HELD' AND amount = 20000"))
                .isEqualTo(1);
        // 카드 Attempt 금액은 주문 금액이 아니라 카드 Leg 금액이다
        assertThat(count("SELECT amount FROM payment_attempt")).isEqualTo(60_000);
        assertAccount(30_000, 20_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void concurrentPointOnlyPaymentsReserveOnce() throws Exception {
        testOrders.create("O-T1", Channel.ONLINE, 8_000);
        testOrders.create("O-T2", Channel.ONLINE, 8_000);
        earn(10_000);

        List<Object> results = payConcurrently(pointOnly("K-1", "O-T1", 8_000), pointOnly("K-2", "O-T2", 8_000));

        assertThat(results).filteredOn(PayOutcome.class::isInstance).singleElement()
                .satisfies(result -> {
                    assertThat(((PayOutcome) result).created()).isTrue();
                    assertThat(((PayOutcome) result).view().status()).isEqualTo(PaymentStatus.PAID);
                });
        assertThat(results).filteredOn(String.class::isInstance).containsExactly("INSUFFICIENT_POINTS");
        assertThat(count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment")).isEqualTo(1);
        assertAccount(2_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void concurrentCompositePaymentsReserveOnce() throws Exception {
        testOrders.create("O-T3", Channel.ONLINE, AMOUNT);
        testOrders.create("O-T4", Channel.ONLINE, AMOUNT);
        earn(10_000);
        cardResultIsUnknown();

        List<Object> results = payConcurrently(composite("K-1", "O-T3", 72_000, 8_000),
                composite("K-2", "O-T4", 72_000, 8_000));

        assertThat(results).filteredOn(PayOutcome.class::isInstance).singleElement()
                .satisfies(result -> assertThat(((PayOutcome) result).view().status())
                        .isEqualTo(PaymentStatus.UNKNOWN));
        assertThat(results).filteredOn(String.class::isInstance).containsExactly("INSUFFICIENT_POINTS");
        verify(gateway, times(1)).authorize(any());
        assertThat(count("SELECT COUNT(*) FROM payment")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_attempt")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM point_reservation WHERE status = 'HELD'")).isEqualTo(1);
        assertAccount(10_000, 8_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void memberWithoutAccountIs422WithoutRows() {
        testOrders.create("O-N1", Channel.ONLINE, AMOUNT);

        assertThat(payOrCode(composite("K-1", "O-N1", 60_000, 20_000))).isEqualTo("INSUFFICIENT_POINTS");

        assertNoPaymentRows();
        assertThat(count("SELECT COUNT(*) FROM point_account")).isZero();
        verify(gateway, never()).authorize(any());
    }

    @Test
    void insufficientPointsAllowsSameKeyRetry() {
        testOrders.create("O-R1", Channel.ONLINE, 8_000);
        earn(5_000);
        assertThat(payOrCode(pointOnly("K-1", "O-R1", 8_000))).isEqualTo("INSUFFICIENT_POINTS");
        assertNoPaymentRows();

        earn(3_000);
        PayOutcome retry = paymentService.pay(pointOnly("K-1", "O-R1", 8_000));

        assertThat(retry.created()).isTrue();
        assertThat(retry.view().status()).isEqualTo(PaymentStatus.PAID);
        assertAccount(0, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void spendableNotAvailableDecides() {
        testOrders.create("O-E1", Channel.ONLINE, 2_001);
        testOrders.create("O-E2", Channel.ONLINE, 2_000);
        testPoints.earn(MEMBER_ID, 8_000, testTime.now().plus(Duration.ofHours(1)));
        earn(2_000);
        testTime.advance(Duration.ofHours(2));

        // 만료분이 balance에 남아 사용 가능 잔액은 10,000이지만 유효 Lot은 2,000이다
        assertThat(payOrCode(pointOnly("K-1", "O-E1", 2_001))).isEqualTo("INSUFFICIENT_POINTS");
        assertNoPaymentRows();
        PayOutcome paid = paymentService.pay(pointOnly("K-2", "O-E2", 2_000));

        assertThat(paid.view().status()).isEqualTo(PaymentStatus.PAID);
        assertAccount(8_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void sameKeyReplayDuringUnknownDoesNotReserveAgain() {
        testOrders.create("O-U1", Channel.ONLINE, AMOUNT);
        earn(30_000);
        cardResultIsUnknown();
        PayOutcome first = paymentService.pay(composite("K-1", "O-U1", 60_000, 20_000));
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID);

        PayOutcome replay = paymentService.pay(composite("K-1", "O-U1", 60_000, 20_000));

        assertThat(replay.created()).isFalse();
        assertThat(replay.view().paymentId()).isEqualTo(first.view().paymentId());
        assertThat(replay.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(before);
        verify(gateway, times(1)).authorize(any());
    }
}
