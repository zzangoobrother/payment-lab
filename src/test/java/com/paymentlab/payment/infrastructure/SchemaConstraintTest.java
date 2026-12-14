package com.paymentlab.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.order.OrderStub;
import com.paymentlab.order.OrderStubRepository;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentAttempt;
import com.paymentlab.payment.domain.PaymentEntry;
import com.paymentlab.payment.domain.PaymentLeg;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.idempotency.IdempotencyRequest;
import com.paymentlab.shared.idempotency.IdempotencyRequestRepository;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class SchemaConstraintTest extends IntegrationTest {

    private static final Money AMOUNT = Money.won(1_000);
    private static final int MYSQL_ER_CHECK_CONSTRAINT_VIOLATED = 3819;

    @Autowired
    OrderStubRepository orderRepository;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    PaymentLegRepository legRepository;
    @Autowired
    PaymentAttemptRepository attemptRepository;
    @Autowired
    PaymentEntryRepository entryRepository;
    @Autowired
    IdempotencyRequestRepository idempotencyRepository;
    @Autowired
    PlatformTransactionManager transactionManager;

    @Test
    void unknownAttemptRequiresNextCheckAt() {
        long legId = savedLeg("O-1").id();
        String insert = "INSERT INTO payment_attempt (leg_id, operation, attempt_no, provider, merchant_request_id,"
                + " amount, status, next_check_at, version, created_at, updated_at)"
                + " VALUES (?, 'AUTHORIZE', 1, 'A', ?, 1000, 'UNKNOWN', ?, 0, NOW(6), NOW(6))";

        // 도메인 가드를 우회해 네이티브 SQL로 넣어도 DB CHECK가 막아야 한다
        // Spring은 CHECK 위반(MySQL 3819)을 범주화하지 않으므로 원인 SQLException의 에러 코드로 확인한다
        assertThatThrownBy(() -> jdbcTemplate.update(insert, legId, "M-1", null))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasRootCauseInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e.getCause()).getErrorCode())
                        .isEqualTo(MYSQL_ER_CHECK_CONSTRAINT_VIOLATED));

        // 같은 형태라도 next_check_at이 있으면 들어간다 (CHECK만이 원인임을 확인)
        assertThat(jdbcTemplate.update(insert, legId, "M-1", java.sql.Timestamp.from(Instant.now()))).isEqualTo(1);
    }

    @Test
    void duplicateSourceRefIsRejected() {
        PaymentAttempt first = succeededAttempt("O-1", "A", "M-1", "TX-1");
        PaymentAttempt second = succeededAttempt("O-2", "A", "M-2", "TX-1");
        assertThat(second.sourceRef()).isEqualTo(first.sourceRef());

        entryRepository.saveAndFlush(PaymentEntry.authorized(first, Instant.now()));

        assertThatThrownBy(() -> entryRepository.saveAndFlush(PaymentEntry.authorized(second, Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(entryRepository.count()).isEqualTo(1);
    }

    @Test
    void duplicateIdempotencyKeyIsRejected() {
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "KEY-1"));

        assertThatThrownBy(() -> idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "KEY-1")))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 다른 operation이면 같은 키도 허용된다 (제약이 복합 키임을 확인)
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "REFUND", "KEY-1"));
    }

    @Test
    void identifiersAreCaseSensitive() {
        // 주문 참조: 같은 채널에서 대소문자만 다른 두 주문
        testOrders.create("O-ABC", Channel.ONLINE, 1_000);
        testOrders.create("O-abc", Channel.ONLINE, 1_000);
        assertThat(lockedOrderRef("O-ABC")).isEqualTo("O-ABC");
        assertThat(lockedOrderRef("O-abc")).isEqualTo("O-abc");

        // 멱등성 키
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "ABC"));
        idempotencyRepository.saveAndFlush(idempotency("ONLINE", "PAY", "abc"));
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("ONLINE", "PAY", "ABC")).isPresent();
        assertThat(idempotencyRepository.findByClientScopeAndOperationAndIdemKey("ONLINE", "PAY", "abc")).isPresent();
        assertThat(idempotencyRepository.count()).isEqualTo(2);

        // 가맹점 요청 ID, 외부 거래 ID, 원장 참조
        PaymentAttempt upper = succeededAttempt("O-1", "A", "M-ABC", "TX-1");
        PaymentAttempt lower = succeededAttempt("O-2", "A", "M-abc", "tx-1");
        PaymentEntry upperEntry = entryRepository.saveAndFlush(PaymentEntry.authorized(upper, Instant.now()));
        PaymentEntry lowerEntry = entryRepository.saveAndFlush(PaymentEntry.authorized(lower, Instant.now()));
        assertThat(upperEntry.sourceRef()).isEqualTo("A:TX-1");
        assertThat(lowerEntry.sourceRef()).isEqualTo("A:tx-1");
        assertThat(entryRepository.count()).isEqualTo(2);
        assertThat(attemptRepository.findById(upper.id())).get()
                .satisfies(a -> {
                    assertThat(a.merchantRequestId()).isEqualTo("M-ABC");
                    assertThat(a.extTxId()).isEqualTo("TX-1");
                });
        assertThat(attemptRepository.findById(lower.id())).get()
                .satisfies(a -> {
                    assertThat(a.merchantRequestId()).isEqualTo("M-abc");
                    assertThat(a.extTxId()).isEqualTo("tx-1");
                });
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_entry WHERE source_ref = ?", Integer.class, "A:tx-1")).isEqualTo(1);
    }

    @Test
    void duplicateOrderRefPerChannelIsRejected() {
        testOrders.create("O-1", Channel.ONLINE, 1_000);

        assertThatThrownBy(() -> testOrders.create("O-1", Channel.ONLINE, 2_000))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 다른 채널이면 같은 주문 참조도 허용된다
        testOrders.create("O-1", Channel.POS, 1_000);
    }

    @Test
    void findForUpdateLocksOrderRow() throws Exception {
        testOrders.create("O-LOCK", Channel.ONLINE, 1_000);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        CountDownLatch aLocked = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch bStarted = new CountDownLatch(1);
        AtomicBoolean aAboutToCommit = new AtomicBoolean(false);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = executor.submit(() -> tx.executeWithoutResult(status -> {
                orderRepository.findForUpdate(Channel.ONLINE, "O-LOCK").orElseThrow();
                // 실제 DB 커밋 직전에 표시한다. B가 반환했다면 이 표시는 이미 되어 있어야 한다.
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void beforeCommit(boolean readOnly) {
                        aAboutToCommit.set(true);
                    }
                });
                aLocked.countDown();
                await(releaseA);
            }));
            assertThat(aLocked.await(30, TimeUnit.SECONDS)).isTrue();

            // B가 반환할 때 A의 커밋 직전 표시가 이미 있었는지 기록한다
            Future<Boolean> b = executor.submit(() -> tx.execute(status -> {
                bStarted.countDown();
                orderRepository.findForUpdate(Channel.ONLINE, "O-LOCK").orElseThrow();
                return aAboutToCommit.get();
            }));
            assertThat(bStarted.await(30, TimeUnit.SECONDS)).isTrue();
            waitUntilLockWaitObserved();
            assertThat(b.isDone()).as("A가 잠금을 쥔 동안 B는 반환하면 안 된다").isFalse();

            releaseA.countDown();
            a.get(30, TimeUnit.SECONDS);
            assertThat(b.get(30, TimeUnit.SECONDS)).as("B는 A가 커밋을 시작한 뒤에만 반환해야 한다").isTrue();
        } finally {
            releaseA.countDown();
            executor.shutdownNow();
        }
    }

    /** MySQL이 실제로 행 잠금 대기를 보고할 때까지 기다린다. 고정 sleep이 아니라 상태 폴링이다. */
    private void waitUntilLockWaitObserved() throws InterruptedException {
        // performance_schema 조회에는 권한이 필요하므로 root 계정으로 별도 연결한다
        JdbcTemplate rootJdbc = new JdbcTemplate(
                new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            Integer waits = rootJdbc.queryForObject(
                    "SELECT COUNT(*) FROM performance_schema.data_lock_waits", Integer.class);
            if (waits != null && waits > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("B의 잠금 대기가 관측되지 않았다");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch 대기 시간 초과");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** 비관적 잠금 조회는 트랜잭션이 필요하므로 별도 트랜잭션에서 조회해 주문 참조를 돌려준다. */
    private String lockedOrderRef(String orderRef) {
        return new TransactionTemplate(transactionManager).execute(status ->
                orderRepository.findForUpdate(Channel.ONLINE, orderRef).map(OrderStub::orderRef).orElse(null));
    }

    private IdempotencyRequest idempotency(String scope, String operation, String key) {
        return IdempotencyRequest.of(scope, operation, key, "0".repeat(64), 1L, Instant.now());
    }

    private PaymentLeg savedLeg(String orderRef) {
        Payment payment = paymentRepository.save(Payment.start(orderRef, Channel.ONLINE, 1L, AMOUNT,
                List.of(new LegSpec(PaymentMethod.CARD, AMOUNT)), Instant.now()));
        return legRepository.save(PaymentLeg.start(payment.id(), PaymentMethod.CARD, AMOUNT));
    }

    /** Payment, Leg, SUCCEEDED Attempt를 저장해 돌려준다. 원장 참조는 provider와 extTxId에서 파생된다. */
    private PaymentAttempt succeededAttempt(String orderRef, String provider, String merchantRequestId,
            String extTxId) {
        PaymentLeg leg = savedLeg(orderRef);
        PaymentAttempt attempt = attemptRepository.save(
                PaymentAttempt.authorizeSending(leg.id(), provider, merchantRequestId, AMOUNT, Instant.now()));
        attempt.markSucceeded(extTxId);
        return attemptRepository.saveAndFlush(attempt);
    }
}
