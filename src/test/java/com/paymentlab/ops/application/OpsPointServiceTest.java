package com.paymentlab.ops.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.paymentlab.point.application.EarnCommand;
import com.paymentlab.point.application.EarnResult;
import com.paymentlab.point.application.PointBalanceQuery;
import com.paymentlab.shared.money.Money;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.hibernate.exception.ConstraintViolationException;
import org.hibernate.exception.LockAcquisitionException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;

/** 적립 트랜잭션을 다시 시도하는 규칙. */
class OpsPointServiceTest {

    private static final Instant NOW = Instant.parse("2027-01-01T00:00:00Z");
    private static final String OPERATOR = "op-kim_1";
    private static final EarnCommand COMMAND =
            new EarnCommand(7L, Money.won(10_000), NOW.plusSeconds(3600), "E-unit");
    private static final EarnResult CREATED =
            new EarnResult(1L, 7L, Money.won(10_000), NOW.plusSeconds(3600), false);
    private static final EarnResult REPLAYED =
            new EarnResult(1L, 7L, Money.won(10_000), NOW.plusSeconds(3600), true);

    private final OpsPointEarnTransaction transaction = mock(OpsPointEarnTransaction.class);
    private final OpsPointService service = new OpsPointService(transaction, mock(PointBalanceQuery.class),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void deadlockThenSuccessReturnsSecondResult() {
        when(transaction.earn(any(), any(), any())).thenThrow(lockFailure(1213)).thenReturn(CREATED);

        assertThat(service.earn(COMMAND, OPERATOR)).isEqualTo(CREATED);
        verifyAttempts(2);
    }

    @Test
    void deadlockThenEarnRefViolationThenReplayTakesThreeAttempts() {
        when(transaction.earn(any(), any(), any()))
                .thenThrow(lockFailure(1213))
                .thenThrow(violation("point_lot.uk_point_lot_earn_ref"))
                .thenReturn(REPLAYED);

        assertThat(service.earn(COMMAND, OPERATOR)).isEqualTo(REPLAYED);
        verifyAttempts(3);
    }

    @Test
    void thirdDeadlockPropagates() {
        CannotAcquireLockException last = lockFailure(1213);
        when(transaction.earn(any(), any(), any()))
                .thenThrow(lockFailure(1213))
                .thenThrow(lockFailure(1213))
                .thenThrow(last)
                .thenReturn(CREATED);

        assertThatThrownBy(() -> service.earn(COMMAND, OPERATOR)).isSameAs(last);
        verifyAttempts(3);
    }

    @Test
    void lockWaitTimeoutIsNotRetried() {
        CannotAcquireLockException timeout = lockFailure(1205);
        when(transaction.earn(any(), any(), any())).thenThrow(timeout).thenReturn(CREATED);

        assertThatThrownBy(() -> service.earn(COMMAND, OPERATOR)).isSameAs(timeout);
        verifyAttempts(1);
    }

    @Test
    void otherConstraintViolationIsNotRetried() {
        DataIntegrityViolationException other = violation("point_account.PRIMARY");
        when(transaction.earn(any(), any(), any())).thenThrow(other).thenReturn(CREATED);

        assertThatThrownBy(() -> service.earn(COMMAND, OPERATOR)).isSameAs(other);
        verifyAttempts(1);
    }

    private void verifyAttempts(int attempts) {
        verify(transaction, times(attempts)).earn(COMMAND, OPERATOR, NOW);
    }

    private static CannotAcquireLockException lockFailure(int vendorCode) {
        SQLException cause = new SQLException("잠금 실패", "40001", vendorCode);
        return new CannotAcquireLockException("잠금 실패", new LockAcquisitionException("잠금 실패", cause));
    }

    private static DataIntegrityViolationException violation(String constraintName) {
        SQLException cause = new SQLException("제약 위반", "23000", 1062);
        return new DataIntegrityViolationException("제약 위반",
                new ConstraintViolationException("제약 위반", cause, constraintName));
    }
}
