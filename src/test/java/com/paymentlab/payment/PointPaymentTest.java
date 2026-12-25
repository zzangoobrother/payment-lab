package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import com.paymentlab.support.TestTime;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 복합결제·포인트 단독 결제 TX1(설계 5.3). 복합결제는 카드 결과를 Unknown으로 고정해 비최종(예약 HELD) 상태까지
 * 확인한다. 카드 결과의 포인트 반영은 {@link CompositeResultTest}가 본다.
 */
class PointPaymentTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;

    /** 예약은 계정 행 잠금 조회로 시작하므로, 이 조회를 가로채면 잠금 직전에 끼어들 수 있다. */
    @MockitoSpyBean
    private PointAccountRepository accounts;

    /** 계정 잠금 조회 직전에 beforeLock을 실행한다. */
    private void beforeAccountLock(Callable<?> beforeLock) {
        // 저장소 프록시의 스파이는 실제 객체에 위임하는 기본 응답을 쓰므로 callRealMethod를 부를 수 없다
        var delegate = mockingDetails(accounts).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            beforeLock.call();
            return delegate.answer(invocation);
        }).when(accounts).findForUpdate(anyLong());
    }

    private long earn(long amount) {
        return testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    /** 계정 잠금을 기다리는 사이 Lot이 만료되면, 잠금을 얻은 시각 기준으로 그 Lot은 배분하지 않는다. */
    @Test
    void reserveJudgesExpiryAfterLockWait() {
        testOrders.create("O-X", Channel.ONLINE, 20_000);
        long expiring = testPoints.earn(MEMBER_ID, 20_000, testTime.now().plus(Duration.ofHours(1)));
        long alive = testPoints.earn(MEMBER_ID, 20_000, testTime.now().plus(Duration.ofDays(30)));
        beforeAccountLock(() -> {
            testTime.advance(Duration.ofHours(2));
            return null;
        });

        PayOutcome paid = paymentService.pay(pointOnly("K-X", "O-X", 20_000));

        assertThat(paid.view().status()).isEqualTo(PaymentStatus.PAID);
        assertThat(jdbcTemplate.queryForList("SELECT lot_id FROM point_reservation_lot", Long.class))
                .containsExactly(alive);
        assertThat(count("SELECT remaining FROM point_lot WHERE id = ?", expiring)).isEqualTo(20_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    private static PayCommand pointOnly(String key, String orderRef, long amount) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(amount))), null);
    }

    private static PayCommand composite(String key, String orderRef, long card, long point) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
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

    /** 처음 두 예약을 계정 잠금 직전에 서로 기다리게 해, 두 TX1이 계정 잠금 전에 겹치게 한다. */
    private AtomicInteger gateReservations() {
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger entries = new AtomicInteger();
        beforeAccountLock(() -> {
            if (entries.incrementAndGet() <= 2) {
                barrier.await(5, TimeUnit.SECONDS);
            }
            return null;
        });
        return entries;
    }

    /** MySQL이 orders 행 잠금 대기를 보고할 때까지 상태를 폴링한다(상한 5초). */
    private void awaitOrderLockWait() throws InterruptedException {
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate root = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Long waits = root.queryForObject("""
                    SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                    JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                    WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = 'orders'""", Long.class,
                    MYSQL.getDatabaseName());
            if (waits > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("두 번째 요청의 주문 잠금 대기가 관측되지 않았다");
    }

    private LocalDateTime utc(String sql) {
        return jdbcTemplate.queryForObject(sql, LocalDateTime.class);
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
                results.add(future.get(5, TimeUnit.SECONDS));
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
        AtomicReference<AuthorizationRequest> sent = new AtomicReference<>();
        AtomicReference<List<Long>> committed = new AtomicReference<>();
        doAnswer(invocation -> {
            sent.set(invocation.getArgument(0));
            // 호출 스레드에는 트랜잭션이 없으므로 새 연결로 커밋된 상태만 읽는다
            committed.set(List.of(
                    count("SELECT COUNT(*) FROM point_reservation WHERE status = 'HELD' AND amount = 20000"),
                    count("SELECT COUNT(*) FROM payment_attempt WHERE status = 'SENDING'"),
                    count("SELECT COUNT(*) FROM recovery_task t JOIN payment_attempt a ON a.id = t.attempt_id")));
            return new GatewayResult.Unknown("test");
        }).when(gateway).authorize(any());

        PayOutcome outcome = paymentService.pay(composite("K-1", "O-C1", 60_000, 20_000));

        assertThat(committed.get()).containsExactly(1L, 1L, 1L);
        // 카드 요청·Attempt 금액은 주문 금액이 아니라 카드 Leg 금액이다
        assertThat(sent.get().amount()).isEqualTo(Money.won(60_000));
        assertThat(count("SELECT amount FROM payment_attempt")).isEqualTo(60_000);
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(outcome.view().legs()).extracting(leg -> leg.method())
                .containsExactly(PaymentMethod.CARD, PaymentMethod.POINT);
        assertAccount(30_000, 20_000);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void sendingLeaseStartsAfterPointReservationWait() {
        testOrders.create("O-L1", Channel.ONLINE, AMOUNT);
        earn(30_000);
        // 계정·Lot 잠금 대기를 SENDING lease(10초)보다 긴 시계 이동으로 재현한다
        beforeAccountLock(() -> {
            testTime.advance(Duration.ofSeconds(11));
            return null;
        });
        AtomicReference<AuthorizationRequest> sent = new AtomicReference<>();
        List<LocalDateTime> times = new ArrayList<>();
        doAnswer(invocation -> {
            sent.set(invocation.getArgument(0));
            times.add(utc("SELECT lease_until FROM payment_attempt"));
            times.add(utc("SELECT next_run_at FROM recovery_task"));
            times.add(utc("SELECT created_at FROM payment_attempt"));
            return new GatewayResult.Unknown("test");
        }).when(gateway).authorize(any());

        paymentService.pay(composite("K-1", "O-L1", 60_000, 20_000));

        Instant afterReservation = TestTime.BASE_TIME.plusSeconds(11);
        LocalDateTime leaseUntil = LocalDateTime.ofInstant(afterReservation.plusSeconds(10), ZoneOffset.UTC);
        assertThat(times).containsExactly(leaseUntil, leaseUntil,
                LocalDateTime.ofInstant(afterReservation, ZoneOffset.UTC));
        assertThat(sent.get().requestedAt()).isEqualTo(afterReservation);
    }

    @Test
    void concurrentPointOnlyPaymentsReserveOnce() throws Exception {
        testOrders.create("O-T1", Channel.ONLINE, 8_000);
        testOrders.create("O-T2", Channel.ONLINE, 8_000);
        earn(10_000);
        AtomicInteger entries = gateReservations();

        List<Object> results = payConcurrently(pointOnly("K-1", "O-T1", 8_000), pointOnly("K-2", "O-T2", 8_000));

        // 두 예약(2회) 뒤, 성공한 쪽의 확정이 계정을 한 번 더 잠근다
        assertThat(entries.get()).isEqualTo(3);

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
        AtomicInteger entries = gateReservations();

        List<Object> results = payConcurrently(composite("K-1", "O-T3", 72_000, 8_000),
                composite("K-2", "O-T4", 72_000, 8_000));

        assertThat(entries.get()).isEqualTo(2);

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
    void concurrentSameKeySameOrderReservesOnce() throws Exception {
        testOrders.create("O-S1", Channel.ONLINE, AMOUNT);
        earn(30_000);
        cardResultIsUnknown();
        // 먼저 주문 잠금을 잡은 요청을, 다른 요청이 그 잠금을 기다리는 것이 보일 때까지 TX1 안에 붙잡는다
        beforeAccountLock(() -> {
            awaitOrderLockWait();
            return null;
        });
        PayCommand command = composite("K-1", "O-S1", 60_000, 20_000);

        List<Object> results = payConcurrently(command, command);

        assertThat(results).allSatisfy(result -> assertThat(result).isInstanceOf(PayOutcome.class));
        assertThat(results).extracting(result -> ((PayOutcome) result).created())
                .containsExactlyInAnyOrder(true, false);
        assertThat(results).extracting(result -> ((PayOutcome) result).view().paymentId())
                .containsOnly(count("SELECT id FROM payment"));
        assertThat(count("SELECT COUNT(*) FROM payment")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM point_reservation")).isEqualTo(1);
        verify(gateway, times(1)).authorize(any());
        assertAccount(30_000, 20_000);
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
