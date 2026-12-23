package com.paymentlab.point.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.PointInvariants;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class PointEarnServiceTest extends IntegrationTest {

    private static final long MEMBER = 7L;

    @Autowired
    private PointEarnService service;

    @Autowired
    private PointBalanceQuery balanceQuery;

    @Autowired
    private TransactionTemplate transactions;

    private EarnResult earn(EarnCommand command) {
        return transactions.execute(status -> service.earn(command, testTime.now()));
    }

    private EarnCommand command(long memberId, long amount, Instant expiresAt, String earnRef) {
        return new EarnCommand(memberId, Money.won(amount), expiresAt, earnRef);
    }

    private Instant inDays(int days) {
        return testTime.now().plus(days, ChronoUnit.DAYS);
    }

    private long count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }

    @Test
    void earnRequiresCallerTransaction() {
        assertThatThrownBy(() -> service.earn(command(MEMBER, 1_000, inDays(1), "E-1"), testTime.now()))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void expiresAtIsTruncatedBeforeStoringAndReplayComparison() {
        Instant expiresAt = inDays(1).plusNanos(123_456_789);
        Instant truncated = expiresAt.truncatedTo(ChronoUnit.MICROS);

        EarnResult first = earn(command(MEMBER, 1_000, expiresAt, "E-1"));
        EarnResult replay = earn(command(MEMBER, 1_000, expiresAt, "E-1"));

        assertThat(first.replayed()).isFalse();
        assertThat(first.expiresAt()).isEqualTo(truncated);
        assertThat(replay).isEqualTo(new EarnResult(first.lotId(), MEMBER, Money.won(1_000), truncated, true));
        assertThat(count("point_lot")).isEqualTo(1);
        assertThat(count("point_ledger")).isEqualTo(1);
        // 시각은 UTC 그대로 저장한다
        assertThat(jdbcTemplate.queryForObject("SELECT created_at FROM point_account WHERE member_id = ?",
                LocalDateTime.class, MEMBER))
                .isEqualTo(LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC));
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void differentMemberAmountOrExpiryWithSameEarnRefConflicts() {
        Instant expiresAt = inDays(1);
        earn(command(MEMBER, 1_000, expiresAt, "E-1"));

        List.of(command(8L, 1_000, expiresAt, "E-1"), command(MEMBER, 1_001, expiresAt, "E-1"),
                command(MEMBER, 1_000, inDays(2), "E-1"))
                .forEach(changed -> assertThatThrownBy(() -> earn(changed))
                        .isInstanceOf(EarnConflictException.class));

        assertThat(count("point_account")).isEqualTo(1);
        assertThat(count("point_ledger")).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void newEarnExpiringNowIsRejectedWithoutRows() {
        assertThatThrownBy(() -> earn(command(MEMBER, 1_000, testTime.now(), "E-1")))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(count("point_account")).isZero();
        assertThat(count("point_lot")).isZero();
    }

    @Test
    void earnIntoExistingAccountAddsToBalance() {
        earn(command(MEMBER, 1_000, inDays(1), "E-1"));
        earn(command(MEMBER, 2_000, inDays(1), "E-2"));

        assertThat(balanceQuery.view(MEMBER, testTime.now()).balance()).isEqualTo(Money.won(3_000));
        assertThat(count("point_account")).isEqualTo(1);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void balanceLimitExceededThrowsAndWritesNothing() {
        earn(command(MEMBER, 10_000, inDays(1), "E-1"));
        PointInvariants.Snapshot before = PointInvariants.snapshot(jdbcTemplate, MEMBER);

        assertThatThrownBy(() -> earn(command(MEMBER, Long.MAX_VALUE - 9_999, inDays(1), "E-over")))
                .isInstanceOf(PointEarnService.BalanceLimitExceededException.class);

        assertThat(PointInvariants.snapshot(jdbcTemplate, MEMBER)).isEqualTo(before);
        PointInvariants.check(jdbcTemplate, MEMBER);
    }

    @Test
    void balanceOfUnknownMemberIsZero() {
        assertThat(balanceQuery.view(MEMBER, testTime.now())).isEqualTo(new PointBalanceView(MEMBER, Money.ZERO,
                Money.ZERO, Money.ZERO, Money.ZERO, List.of()));
        assertThat(count("point_account")).isZero();
    }
}
