package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.ops.application.OpsPointService;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelCompletion;
import com.paymentlab.payment.application.CancelHooks;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelPreparation;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.application.PreparedCancel;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLedgerRepository;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 복합결제·포인트 단독 결제의 취소와 포인트 복원(설계 5.5, 5.6). */
class PointCancelTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;
    private static final long TOTAL = 100_000;
    private static final long CARD = 80_000;
    private static final long POINT = 20_000;
    private static final String OWNER = "point-cancel-worker";

    @Autowired
    private CancelService cancelService;
    @Autowired
    private PaymentCompletion completion;
    @Autowired
    private RecoveryWorker worker;
    @Autowired
    private OpsPointService opsPoints;
    @Autowired
    private CancelPreparation cancelPreparation;
    @Autowired
    private CancelCompletion cancelCompletion;
    @MockitoSpyBean
    private PointAccountRepository accounts;
    @MockitoSpyBean
    private PointLedgerRepository ledger;
    @MockitoSpyBean
    private CancelHooks hooks;

    private void earn(long amount) {
        testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    private static PayCommand composite(String orderRef) {
        return new PayCommand(TestCallers.MEMBER, "K-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(CARD)),
                        new LegSpec(PaymentMethod.POINT, Money.won(POINT))), "mock-approve");
    }

    private long paidComposite(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, TOTAL);
        long paymentId = paymentService.pay(composite(orderRef)).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    private long paidPointOnly(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, POINT);
        long paymentId = paymentService.pay(new PayCommand(TestCallers.MEMBER,
                "K-" + orderRef, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(POINT))), null)).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        return paymentId;
    }

    private CancelOutcome cancel(long paymentId, String key) {
        return cancelService.cancel(new CancelCommand(TestCallers.MEMBER, key, paymentId));
    }

    private String legStatus(long paymentId, PaymentMethod method) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ? AND method = ?",
                String.class, paymentId, method.name());
    }

    private String reservationStatus() {
        return jdbcTemplate.queryForObject("SELECT status FROM point_reservation", String.class);
    }

    private long ledgerCount(String action) {
        return count("SELECT COUNT(*) FROM point_ledger WHERE action = ?", action);
    }

    private long cancelEntries() {
        return count("SELECT COUNT(*) FROM payment_entry WHERE action = 'CANCEL'");
    }

    private List<String> cancelKeyRows() {
        return jdbcTemplate.queryForList(
                "SELECT idem_key FROM idempotency_request WHERE operation = 'CANCEL_PAYMENT' ORDER BY idem_key",
                String.class);
    }

    private void assertAccount(long balance, long reserved) {
        PointInvariants.Totals totals = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals();
        assertThat(totals.balance()).isEqualTo(balance);
        assertThat(totals.reserved()).isEqualTo(reserved);
    }

    private void assertPointRestored(long paymentId) {
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("CANCELED");
        assertThat(ledgerCount("RESTORE")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.method = 'POINT' AND e.action = 'CANCEL' AND e.attempt_id IS NULL"
                + " AND e.amount = ? AND e.source_ref = CONCAT('POINT:RESTORE:', l.id, ':', e.cancel_id)", POINT))
                .isEqualTo(1);
    }

    @Test
    void compositeCancelRestoresPointsWithCard() {
        earn(30_000);
        long paymentId = paidComposite("O-1");

        CancelOutcome outcome = cancel(paymentId, "C-1");

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertPointRestored(paymentId);
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("CANCELED");
        assertThat(reservationStatus()).isEqualTo("RESTORED");
        assertThat(cancelEntries()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForList("SELECT canceled_amount = amount FROM payment_leg WHERE payment_id = ?",
                Long.class, paymentId)).containsExactly(1L, 1L);
        assertAccount(30_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void rejectedCardCancelLeavesPointsUsed() {
        earn(30_000);
        long paymentId = paidComposite("O-2");
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID);

        CancelOutcome outcome = cancel(paymentId, "C-2");

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("APPROVED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(reservationStatus()).isEqualTo("CONFIRMED");
        assertThat(cancelEntries()).isZero();
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(before);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void notProcessedCardCancelLeavesPointsUsed() {
        earn(30_000);
        long paymentId = paidComposite("O-8");
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID);
        // 취소 요청이 결제사에 전달되지 않는다
        doThrow(new IllegalStateException("전송 전 중단 재현")).when(gateway).cancel(any());

        assertThat(cancel(paymentId, "C-8").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(mockGateway.stats().cancelCalls()).isZero();

        // 유효 기한을 넘긴 뒤 조회하면 NOT_FOUND_FINAL로 미처리가 확정된다
        testTime.advance(Duration.ofMinutes(6));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(count("SELECT COUNT(*) FROM payment_attempt WHERE operation = 'CANCEL'"
                + " AND status = 'NOT_SENT'")).isEqualTo(1);
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("APPROVED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(reservationStatus()).isEqualTo("CONFIRMED");
        assertThat(cancelEntries()).isZero();
        assertThat(ledgerCount("RESTORE")).isZero();
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(before);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void pointOnlyCancelIsImmediate() {
        earn(30_000);
        long paymentId = paidPointOnly("O-3");

        CancelOutcome first = cancel(paymentId, "C-3");

        assertThat(first.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertPointRestored(paymentId);
        verify(gateway, never()).cancel(any());
        assertThat(mockGateway.stats().cancelCalls()).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_attempt")).isZero();
        assertThat(count("SELECT COUNT(*) FROM recovery_task")).isZero();
        assertAccount(30_000, 0);
        assertThat(cancelKeyRows()).containsExactly("C-3");

        CancelOutcome replay = cancel(paymentId, "C-3");

        assertThat(replay.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelKeyRows()).containsExactly("C-3");

        CancelOutcome newKey = cancel(paymentId, "C-3b");

        assertThat(newKey.kind()).isEqualTo(CancelResultKind.CANCELED);
        assertThat(cancelKeyRows()).containsExactly("C-3", "C-3b");

        // 같은 취소 키를 다른 결제에 쓰면 거절하고 그 결제는 그대로 둔다
        long other = paidPointOnly("O-3x");
        assertThatThrownBy(() -> cancel(other, "C-3"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.IDEMPOTENCY_KEY_REUSED));
        assertThat(paymentStatus(other)).isEqualTo("PAID");
        assertThat(ledgerCount("RESTORE")).isEqualTo(1);
        assertThat(cancelEntries()).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void concurrentPointOnlyCancelsRestoreOnce() throws Exception {
        earn(30_000);
        long paymentId = paidPointOnly("O-4");
        // 두 요청이 모두 멱등 행이 없다고 본 뒤에 Payment 잠금을 다투게 한다
        CyclicBarrier barrier = new CyclicBarrier(2);
        doAnswer(invocation -> {
            barrier.await(5, TimeUnit.SECONDS);
            return null;
        }).when(hooks).afterIdempotencyMiss(anyLong());

        List<CancelOutcome> outcomes = concurrently(List.of(
                () -> cancel(paymentId, "C-4a"), () -> cancel(paymentId, "C-4b")));

        assertThat(outcomes).extracting(CancelOutcome::kind)
                .containsExactly(CancelResultKind.CANCELED, CancelResultKind.CANCELED);
        assertPointRestored(paymentId);
        assertThat(cancelEntries()).isEqualTo(1);
        assertAccount(30_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void restoreRollbackKeepsCancelingAndRecovers() {
        earn(30_000);
        long paymentId = paidComposite("O-5");
        var delegate = mockingDetails(ledger).getMockCreationSettings().getDefaultAnswer();
        // 결제까지 마친 뒤에 주입한다. 첫 RESTORE 저장만 일시 오류로 실패한다
        doThrow(new TransientDataAccessResourceException("복원 중 일시 오류"))
                .doAnswer(delegate)
                .when(ledger).save(any());

        CancelOutcome first = cancel(paymentId, "C-5");

        assertThat(first.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(cancelEntries()).isZero();
        assertThat(ledgerCount("RESTORE")).isZero();
        assertThat(reservationStatus()).isEqualTo("CONFIRMED");
        assertAccount(10_000, 0);

        testTime.advance(Duration.ofSeconds(31));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);

        assertPointRestored(paymentId);
        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(count("SELECT COUNT(DISTINCT leg_id) FROM payment_entry WHERE action = 'CANCEL'")).isEqualTo(2);
        assertThat(cancelEntries()).isEqualTo(2);
        assertAccount(30_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void reservedLotExpiredBeforeCancelIsExpiredOnRestore() {
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofHours(1)));
        testOrders.create("O-6", Channel.ONLINE, TOTAL);
        // 결제사는 승인하지만 앱은 응답을 받지 못한다
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("test");
        }).when(gateway).authorize(any());
        long paymentId = paymentService.pay(composite("O-6")).view().paymentId();
        assertThat(paymentStatus(paymentId)).isEqualTo("UNKNOWN");

        testTime.advance(Duration.ofHours(2));

        // 만료됐어도 확정 전까지는 예약이 그대로다
        assertThat(reservationStatus()).isEqualTo("HELD");
        assertAccount(30_000, POINT);
        assertThat(ledgerCount("USE")).isZero();
        assertThat(ledgerCount("EXPIRE")).isZero();

        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(ledgerCount("USE")).isEqualTo(1);

        assertThat(cancel(paymentId, "C-6").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertPointRestored(paymentId);
        assertThat(ledgerCount("EXPIRE")).isEqualTo(1);
        assertThat(count("SELECT delta FROM point_ledger WHERE action = 'EXPIRE'")).isEqualTo(-POINT);
        // 복원분은 즉시 만료되고, 쓰지 않은 만료분은 이 흐름에서 건드리지 않는다
        assertAccount(10_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** 복원이 계정 잠금을 기다리는 사이 Lot이 만료되면 RESTORE와 즉시 EXPIRE를 함께 기록한다. */
    @Test
    void restoreJudgesExpiryAfterLockWait() {
        testPoints.earn(MEMBER_ID, 30_000, testTime.now().plus(Duration.ofHours(1)));
        long paymentId = paidPointOnly("O-9");
        var delegate = mockingDetails(accounts).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            testTime.advance(Duration.ofHours(2));
            return delegate.answer(invocation);
        }).when(accounts).findForUpdate(anyLong());

        assertThat(cancel(paymentId, "C-9").kind()).isEqualTo(CancelResultKind.CANCELED);

        assertPointRestored(paymentId);
        assertThat(ledgerCount("EXPIRE")).isEqualTo(1);
        assertThat(count("SELECT delta FROM point_ledger WHERE action = 'EXPIRE'")).isEqualTo(-POINT);
        assertAccount(10_000, 0);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** 예약 상태만 RESTORED이고 RESTORE 원장이 없으면, 카드 취소 결과 반영 전체를 롤백한다. */
    @Test
    void restoredStatusWithoutLedgerKeepsCompositeCanceling() {
        earn(30_000);
        long paymentId = paidComposite("O-10");
        jdbcTemplate.update("UPDATE point_reservation SET status = 'RESTORED'");
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID);

        assertThat(cancel(paymentId, "C-10").kind()).isEqualTo(CancelResultKind.IN_PROGRESS);

        assertThat(mockGateway.stats().cancelCalls()).isEqualTo(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("CANCELING");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(cancelEntries()).isZero();
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(before);
    }

    @Test
    void restoredStatusWithoutLedgerFailsPointOnlyCancel() {
        earn(30_000);
        long paymentId = paidPointOnly("O-11");
        jdbcTemplate.update("UPDATE point_reservation SET status = 'RESTORED'");
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID);

        assertThatThrownBy(() -> cancel(paymentId, "C-11")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RESTORE 원장");

        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(cancelEntries()).isZero();
        assertThat(cancelKeyRows()).isEmpty();
        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID)).isEqualTo(before);
    }

    @Test
    void recoveringPaymentCannotBeCanceled() {
        earn(30_000);
        long paymentId = paidComposite("O-7");
        jdbcTemplate.update("UPDATE payment SET status = 'RECOVERING' WHERE id = ?", paymentId);

        assertThatThrownBy(() -> cancel(paymentId, "C-7"))
                .isInstanceOfSatisfying(PaymentException.class,
                        e -> assertThat(e.code()).isEqualTo(PaymentErrorCode.PAYMENT_NOT_CANCELABLE));

        verify(gateway, never()).cancel(any());
        assertThat(ledgerCount("RESTORE")).isZero();
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /**
     * 네 변경이 각자 계정 행 잠금을 잡기 직전에 모이게 한다. 복원·예약·확정은 계정 잠금 조회에서,
     * 적립은 계정을 처음 잠그는 insertIfAbsent에서 기다린다(적립의 뒤이은 잠금 조회는 다시 기다리지 않는다).
     */
    private AtomicReference<CyclicBarrier> gateAccountLocks(AtomicInteger arrivals) {
        AtomicReference<CyclicBarrier> gate = new AtomicReference<>();
        ThreadLocal<CyclicBarrier> passed = new ThreadLocal<>();
        var delegate = mockingDetails(accounts).getMockCreationSettings().getDefaultAnswer();
        Answer<Object> awaitThenDelegate = invocation -> {
            CyclicBarrier barrier = gate.get();
            if (barrier != null && passed.get() != barrier) {
                passed.set(barrier);
                arrivals.incrementAndGet();
                barrier.await(5, TimeUnit.SECONDS);
            }
            return delegate.answer(invocation);
        };
        doAnswer(awaitThenDelegate).when(accounts).findForUpdate(anyLong());
        doAnswer(awaitThenDelegate).when(accounts).insertIfAbsent(anyLong(), any());
        return gate;
    }

    @Test
    void pointMutationsOfSameMemberDoNotDeadlock() throws Exception {
        int rounds = 20;
        AtomicInteger arrivals = new AtomicInteger();
        AtomicReference<CyclicBarrier> gate = gateAccountLocks(arrivals);
        // 작은 Lot을 많이 만들어 예약이 여러 Lot에 걸치게 한다. 라운드마다 결제 3건이 20,000원씩 쓴다
        for (int i = 0; i < 90; i++) {
            earn(15_000);
        }
        for (int round = 0; round < rounds; round++) {
            testOrders.create("O-R" + round, Channel.ONLINE, TOTAL);
            testOrders.create("O-A" + round, Channel.ONLINE, TOTAL);
            long toCancel = paidComposite("O-C" + round);
            // 취소 TX1과 결제사 취소를 미리 끝내 두고, 동시 구간에서는 복원이 있는 결과 반영만 실행한다
            PreparedCancel canceling = cancelPreparation.prepare(new CancelCommand(TestCallers.MEMBER,
                    "C-R" + round, toCancel));
            CancelResult canceled = gateway.cancel(canceling.request());
            PreparedPayment toConfirm = preparation.prepareAndClaim(composite("O-A" + round));
            GatewayResult approved = gateway.authorize(toConfirm.request());
            String reserveRef = "O-R" + round;
            EarnCommand earnCommand = new EarnCommand(MEMBER_ID, Money.won(15_000),
                    testTime.now().plus(Duration.ofDays(30)), "deadlock-" + round);

            List<Callable<Object>> mutations = List.of(
                    () -> preparation.prepareAndClaim(composite(reserveRef)),
                    () -> {
                        completion.applyResult(toConfirm.attemptId(), approved);
                        return null;
                    },
                    () -> cancelCompletion.applyResult(canceling.cancelAttemptId(), canceled),
                    () -> opsPoints.earn(earnCommand, "op-deadlock"));
            arrivals.set(0);
            gate.set(new CyclicBarrier(mutations.size()));
            List<Object> results = concurrently(mutations);
            gate.set(null);

            assertThat(arrivals.get()).as("round %d", round).isEqualTo(mutations.size());
            assertThat(results.get(2)).as("round %d", round).isEqualTo(Optional.of(CancelResultKind.CANCELED));
            assertThat(paymentStatus(toCancel)).as("round %d", round).isEqualTo("CANCELED");
            assertThat(paymentStatus(toConfirm.paymentId())).as("round %d", round).isEqualTo("PAID");
        }

        assertThat(ledgerCount("RESTORE")).isEqualTo(rounds);
        assertThat(ledgerCount("USE")).isEqualTo(rounds * 2L);
        assertThat(count("SELECT COUNT(*) FROM point_reservation WHERE status = 'HELD'")).isEqualTo(rounds);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** 모두 동시에 출발시키고 5초 안에 끝난 결과를 순서대로 돌려준다. 예외(교착 포함)는 그대로 던진다. */
    private <T> List<T> concurrently(List<Callable<T>> calls) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(calls.size());
        try {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> call : calls) {
                futures.add(executor.submit(() -> {
                    start.await();
                    return call.call();
                }));
            }
            start.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }
}
