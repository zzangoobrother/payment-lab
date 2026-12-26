package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentCompletion;
import com.paymentlab.payment.application.PreparedPayment;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.point.infrastructure.PointAccountRepository;
import com.paymentlab.point.infrastructure.PointLedgerRepository;
import com.paymentlab.recovery.application.ClaimedTask;
import com.paymentlab.recovery.application.RecoveryApplier;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.PointInvariants;
import com.paymentlab.support.RecoveryScenarios;
import com.paymentlab.support.TestCallers;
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
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 카드 결과를 반영하는 트랜잭션에서 포인트를 함께 확정·해제한다(설계 5.3 반영 표). 요청 경로와 복구 경로를 모두 본다. */
@ExtendWith(OutputCaptureExtension.class)
class CompositeResultTest extends RecoveryScenarios {

    /** TestOrders가 만드는 주문의 회원. */
    private static final long MEMBER_ID = 1L;
    private static final long TOTAL = 100_000;
    private static final long CARD = 80_000;
    private static final long POINT = 20_000;
    private static final String OWNER = "composite-worker";

    @Autowired
    private RecoveryWorker worker;
    @Autowired
    private PaymentCompletion completion;
    @Autowired
    private RecoveryApplier recoveryApplier;
    @MockitoSpyBean
    private PointAccountRepository accounts;
    @MockitoSpyBean
    private PointLedgerRepository ledger;

    private void earn(long amount) {
        testPoints.earn(MEMBER_ID, amount, testTime.now().plus(Duration.ofDays(30)));
    }

    private void orderWithPoints(String orderRef) {
        testOrders.create(orderRef, Channel.ONLINE, TOTAL);
        earn(30_000);
    }

    private static PayCommand composite(String key, String orderRef, String token) {
        return new PayCommand(TestCallers.MEMBER, key, orderRef, Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(CARD)),
                        new LegSpec(PaymentMethod.POINT, Money.won(POINT))), token);
    }

    private PayOutcome pay(String orderRef, String token) {
        return paymentService.pay(composite("K-" + orderRef, orderRef, token));
    }

    private void cardResponseLost() {
        // 결제사는 승인하지만 앱은 응답을 받지 못한 상태를 재현한다
        doAnswer(invocation -> {
            invocation.callRealMethod();
            return new GatewayResult.Unknown("test");
        }).when(gateway).authorize(any());
    }

    /** SENDING lease와 첫 조회 시각이 모두 지난 뒤 작업자를 한 번 돌린다. */
    private void runRecovery() {
        testTime.advance(Duration.ofSeconds(31));
        assertThat(worker.runOnce(OWNER)).isEqualTo(1);
    }

    private String legStatus(long paymentId, PaymentMethod method) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment_leg WHERE payment_id = ? AND method = ?",
                String.class, paymentId, method.name());
    }

    private String reservationStatus() {
        return jdbcTemplate.queryForObject("SELECT status FROM point_reservation", String.class);
    }

    private long useCount() {
        return count("SELECT COUNT(*) FROM point_ledger WHERE action = 'USE'");
    }

    private void assertAccount(long balance, long reserved) {
        PointInvariants.Totals totals = PointInvariants.snapshot(jdbcTemplate, MEMBER_ID).totals();
        assertThat(totals.balance()).isEqualTo(balance);
        assertThat(totals.reserved()).isEqualTo(reserved);
    }

    private void assertPaidWithPoints(long paymentId) {
        assertThat(paymentStatus(paymentId)).isEqualTo("PAID");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("APPROVED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("APPROVED");
        assertThat(reservationStatus()).isEqualTo("CONFIRMED");
        assertThat(useCount()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_entry WHERE action = 'AUTHORIZE'")).isEqualTo(2);
        assertThat(count("SELECT SUM(amount) FROM payment_entry WHERE action = 'AUTHORIZE'")).isEqualTo(TOTAL);
        assertThat(count("SELECT COUNT(*) FROM payment_entry e JOIN payment_leg l ON l.id = e.leg_id"
                + " WHERE l.method = 'POINT' AND e.attempt_id IS NULL"
                + " AND e.source_ref = CONCAT('POINT:USE:', l.id)")).isEqualTo(1);
        assertAccount(10_000, 0);
    }

    private void assertFailedAndReleased(long paymentId) {
        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("FAILED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("FAILED");
        assertThat(reservationStatus()).isEqualTo("RELEASED");
        assertThat(useCount()).isZero();
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertAccount(30_000, 0);
    }

    @Test
    void approvedConfirmsPointsInSameTransaction() {
        orderWithPoints("O-1");

        PayOutcome outcome = pay("O-1", "mock-approve");

        assertThat(outcome.created()).isTrue();
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertPaidWithPoints(outcome.view().paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void compositePaidRegardlessOfLegOrder() {
        orderWithPoints("O-2");
        PayCommand pointFirst = new PayCommand(TestCallers.MEMBER, "K-O-2", "O-2", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.POINT, Money.won(POINT)),
                        new LegSpec(PaymentMethod.CARD, Money.won(CARD))), "mock-approve");

        PayOutcome outcome = paymentService.pay(pointFirst);

        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        assertPaidWithPoints(outcome.view().paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void concurrentCompositePaymentsEndWithOnePaid() throws Exception {
        testOrders.create("O-3", Channel.ONLINE, TOTAL);
        testOrders.create("O-4", Channel.ONLINE, TOTAL);
        earn(30_000);
        // 두 TX1이 계정 잠금 직전에 서로를 기다리게 해 예약이 실제로 겹치게 한다
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger entries = new AtomicInteger();
        var delegate = mockingDetails(accounts).getMockCreationSettings().getDefaultAnswer();
        doAnswer(invocation -> {
            if (entries.incrementAndGet() <= 2) {
                barrier.await(5, TimeUnit.SECONDS);
            }
            return delegate.answer(invocation);
        }).when(accounts).findForUpdate(anyLong());

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Object> results = new ArrayList<>();
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (String orderRef : List.of("O-3", "O-4")) {
                futures.add(executor.submit(() -> {
                    start.await();
                    try {
                        return pay(orderRef, "mock-approve");
                    } catch (PaymentException e) {
                        return e.code().name();
                    }
                }));
            }
            start.countDown();
            for (Future<Object> future : futures) {
                results.add(future.get(5, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(results).filteredOn(PayOutcome.class::isInstance).singleElement()
                .satisfies(result -> {
                    PayOutcome outcome = (PayOutcome) result;
                    assertThat(outcome.created()).isTrue();
                    assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
                    assertPaidWithPoints(outcome.view().paymentId());
                });
        assertThat(results).filteredOn(String.class::isInstance).containsExactly("INSUFFICIENT_POINTS");
        verify(gateway, times(1)).authorize(any());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void declineReleasesReservationWithoutUse() {
        orderWithPoints("O-5");

        PayOutcome outcome = pay("O-5", "mock-decline");

        assertFailedAndReleased(outcome.view().paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void lostResponseKeepsHoldUntilNotFoundFinal() {
        orderWithPoints("O-6");
        doReturn(new GatewayResult.Unknown("test")).when(gateway).authorize(any());

        long paymentId = pay("O-6", "mock-approve").view().paymentId();

        assertThat(paymentStatus(paymentId)).isEqualTo("UNKNOWN");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("PROCESSING");
        assertThat(reservationStatus()).isEqualTo("HELD");
        assertAccount(30_000, POINT);

        stubInquiry(new InquiryResult.NotFoundFinal());
        runRecovery();

        assertFailedAndReleased(paymentId);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void lostResponseThenInquiryApprovedConfirms() {
        orderWithPoints("O-7");
        cardResponseLost();

        long paymentId = pay("O-7", "mock-approve").view().paymentId();
        assertThat(reservationStatus()).isEqualTo("HELD");
        assertThat(useCount()).isZero();

        runRecovery();

        assertPaidWithPoints(paymentId);
        verify(gateway, times(1)).authorize(any());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void inquiryDeclinedReleases() {
        orderWithPoints("O-8");
        cardResponseLost();
        long paymentId = pay("O-8", "mock-decline").view().paymentId();

        runRecovery();

        assertFailedAndReleased(paymentId);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void allRoutesNotSentReleases() {
        orderWithPoints("O-9");
        doReturn(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED)).when(gateway).authorize(any());

        long paymentId = pay("O-9", "mock-approve").view().paymentId();

        // 우회(closeForFailover)를 거친 뒤 마지막 결과에서만 해제한다
        verify(gateway, times(2)).authorize(any());
        assertFailedAndReleased(paymentId);
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void pointConfirmRollbackIsRetriedNotCompensated() {
        orderWithPoints("O-10");
        var delegate = mockingDetails(ledger).getMockCreationSettings().getDefaultAnswer();
        // 적립 뒤에 주입한다. 첫 USE 저장만 일시 오류로 실패한다
        doThrow(new TransientDataAccessResourceException("확정 중 일시 오류"))
                .doAnswer(delegate)
                .when(ledger).save(any());

        PayOutcome outcome = pay("O-10", "mock-approve");

        long paymentId = outcome.view().paymentId();
        // 반영 트랜잭션 전체가 롤백된다
        assertThat(paymentStatus(paymentId)).isEqualTo("PROCESSING");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("PROCESSING");
        assertThat(count("SELECT COUNT(*) FROM payment_attempt WHERE status = 'SENDING'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM payment_entry")).isZero();
        assertThat(useCount()).isZero();
        assertThat(reservationStatus()).isEqualTo("HELD");
        assertAccount(30_000, POINT);

        runRecovery();

        assertPaidWithPoints(paymentId);
        verify(gateway, times(1)).authorize(any());
        assertThat(count("SELECT COUNT(*) FROM payment_attempt WHERE operation = 'CANCEL'")).isZero();
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    /** TX1만 실행해 SENDING으로 만들고, 결제사에는 요청을 보내 요청 경로가 아직 반영하지 않은 결과를 얻는다. */
    private Sending sendComposite(String orderRef, String token) {
        orderWithPoints(orderRef);
        PreparedPayment prepared = preparation.prepareAndClaim(composite("K-" + orderRef, orderRef, token));
        return new Sending(prepared.paymentId(), prepared.attemptId(), prepared);
    }

    /** 포인트 행과 결제 원장을 함께 떠서 늦은 결과가 아무것도 바꾸지 않았음을 비교한다. */
    private List<Object> settledState() {
        return List.of(PointInvariants.snapshot(jdbcTemplate, MEMBER_ID),
                jdbcTemplate.queryForList("SELECT * FROM payment_entry ORDER BY id"),
                jdbcTemplate.queryForList("SELECT * FROM payment"),
                jdbcTemplate.queryForList("SELECT * FROM payment_leg ORDER BY id"));
    }

    /** 요청 경로의 응답이 늦어 Unknown으로 처리되고 복구가 먼저 확정한 뒤, 원래 결과를 다시 반영한다. */
    private void lateRequestResultAfterRecovery(Sending sending) {
        GatewayResult original = authorizeAtGateway(sending);
        completion.applyResult(sending.attemptId(), new GatewayResult.Unknown("test"));
        assertThat(paymentStatus(sending.paymentId())).isEqualTo("UNKNOWN");
        assertThat(reservationStatus()).isEqualTo("HELD");
        runRecovery();
        List<Object> settled = settledState();

        completion.applyResult(sending.attemptId(), original);

        assertThat(settledState()).isEqualTo(settled);
    }

    /** 복구 작업자가 선점한 뒤 요청 경로가 먼저 확정하고, 작업자의 조회 결과가 늦게 반영된다. */
    private void lateRecoveryResultAfterRequest(Sending sending, Class<? extends InquiryResult> expectedInquiry) {
        GatewayResult original = authorizeAtGateway(sending);
        testTime.advance(Duration.ofSeconds(11));
        ClaimedTask claimed = claimer.claimNext(OWNER).orElseThrow();
        InquiryResult late = gateway.inquire(claimed.authorizationInquiry());
        assertThat(late).isInstanceOf(expectedInquiry);
        completion.applyResult(sending.attemptId(), original);
        List<Object> settled = settledState();

        assertThat(recoveryApplier.apply(claimed, late)).isEmpty();

        assertThat(settledState()).isEqualTo(settled);
    }

    @Test
    void lateRequestResultAfterRecoveryConfirmedIsIgnored() {
        Sending sending = sendComposite("O-12", "mock-approve");

        lateRequestResultAfterRecovery(sending);

        assertPaidWithPoints(sending.paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void lateRecoveryResultAfterRequestConfirmedIsDiscarded() {
        Sending sending = sendComposite("O-13", "mock-approve");

        lateRecoveryResultAfterRequest(sending, InquiryResult.Approved.class);

        assertPaidWithPoints(sending.paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void lateRequestDeclineAfterRecoveryDeclinedIsIgnored() {
        Sending sending = sendComposite("O-14", "mock-decline");

        lateRequestResultAfterRecovery(sending);

        assertFailedAndReleased(sending.paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void lateRecoveryDeclineAfterRequestDeclinedIsDiscarded() {
        Sending sending = sendComposite("O-15", "mock-decline");

        lateRecoveryResultAfterRequest(sending, InquiryResult.Declined.class);

        assertFailedAndReleased(sending.paymentId());
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }

    @Test
    void unreleasableReservationStaysHeldButCardFailureIsRecorded(CapturedOutput output) {
        orderWithPoints("O-11");
        doAnswer(invocation -> {
            // 배분 행이 사라진 손상 상태. 네 잔액 등식은 배분 행을 보지 않아 그대로 성립한다
            jdbcTemplate.update("DELETE FROM point_reservation_lot");
            return new GatewayResult.Declined("test");
        }).when(gateway).authorize(any());

        long paymentId = pay("O-11", "mock-approve").view().paymentId();

        assertThat(paymentStatus(paymentId)).isEqualTo("FAILED");
        assertThat(legStatus(paymentId, PaymentMethod.CARD)).isEqualTo("FAILED");
        assertThat(legStatus(paymentId, PaymentMethod.POINT)).isEqualTo("FAILED");
        assertThat(reservationStatus()).isEqualTo("HELD");
        assertThat(useCount()).isZero();
        assertAccount(30_000, POINT);
        assertThat(output.getAll().lines().filter(line -> line.contains("이상 예약으로 남깁니다")))
                .singleElement()
                .satisfies(line -> assertThat(line)
                        .contains("WARN", "paymentId=" + paymentId, "reason=ALLOCATION_MISMATCH")
                        .doesNotContain(Long.toString(POINT)));
        PointInvariants.check(jdbcTemplate, MEMBER_ID);
    }
}
