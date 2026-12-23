package com.paymentlab.point.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PointAccountTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");

    private static PointAccount account(long balance) {
        PointAccount account = PointAccount.open(1L, NOW);
        account.credit(Money.won(balance), NOW);
        return account;
    }

    private static void assertAmounts(PointAccount account, long balance, long reserved) {
        assertThat(account.balance()).isEqualTo(Money.won(balance));
        assertThat(account.reserved()).isEqualTo(Money.won(reserved));
        assertThat(account.available()).isEqualTo(Money.won(balance - reserved));
    }

    @Test
    void reserveBeyondAvailableThrowsAndKeepsState() {
        PointAccount account = account(30_000);
        account.reserve(Money.won(20_000), NOW);

        assertThatThrownBy(() -> account.reserve(Money.won(10_001), NOW)).isInstanceOf(IllegalStateException.class);
        assertAmounts(account, 30_000, 20_000);
    }

    @Test
    void confirmMovesReservedAndBalanceTogether() {
        PointAccount account = account(30_000);
        account.reserve(Money.won(20_000), NOW);

        account.confirm(Money.won(20_000), NOW);

        assertAmounts(account, 10_000, 0);
    }

    @Test
    void releaseAndDebitRespectReservedAmount() {
        PointAccount account = account(30_000);
        account.reserve(Money.won(20_000), NOW);

        assertThatThrownBy(() -> account.confirm(Money.won(20_001), NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.release(Money.won(20_001), NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.debit(Money.won(10_001), NOW)).isInstanceOf(IllegalStateException.class);
        assertAmounts(account, 30_000, 20_000);

        account.debit(Money.won(10_000), NOW);
        account.release(Money.won(20_000), NOW);
        assertAmounts(account, 20_000, 0);
    }

    @Test
    void canCreditUpToLongRangeWithoutOverflow() {
        PointAccount account = account(10_000);

        assertThat(account.canCredit(Money.won(Long.MAX_VALUE - 10_000))).isTrue();
        assertThat(account.canCredit(Money.won(Long.MAX_VALUE - 9_999))).isFalse();
        assertThat(account.canCredit(Money.won(Long.MAX_VALUE))).isFalse();
    }

    @Test
    void updatedAtAdvancesOnSuccessfulChange() {
        PointAccount account = PointAccount.open(1L, NOW);

        account.credit(Money.won(1_000), NOW.plusSeconds(1));
        assertThat(account.updatedAt()).isEqualTo(NOW.plusSeconds(1));
        account.reserve(Money.won(500), NOW.plusSeconds(2));
        assertThat(account.updatedAt()).isEqualTo(NOW.plusSeconds(2));
        account.confirm(Money.won(200), NOW.plusSeconds(3));
        assertThat(account.updatedAt()).isEqualTo(NOW.plusSeconds(3));
        account.release(Money.won(300), NOW.plusSeconds(4));
        assertThat(account.updatedAt()).isEqualTo(NOW.plusSeconds(4));
        // 저장 정밀도(마이크로초)로 절삭한다
        account.debit(Money.won(100), NOW.plusSeconds(5).plusNanos(1_999));
        assertThat(account.updatedAt()).isEqualTo(NOW.plusSeconds(5).plusNanos(1_000));
    }

    @Test
    void updatedAtStaysOnRejectedChange() {
        PointAccount account = PointAccount.open(1L, NOW);
        Instant later = NOW.plusSeconds(1);

        assertThatThrownBy(() -> account.reserve(Money.won(1), later)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.confirm(Money.won(1), later)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.release(Money.won(1), later)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.debit(Money.won(1), later)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.credit(Money.ZERO, later)).isInstanceOf(IllegalArgumentException.class);
        assertThat(account.updatedAt()).isEqualTo(NOW);
    }
}
