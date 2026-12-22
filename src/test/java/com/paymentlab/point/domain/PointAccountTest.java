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
        account.credit(Money.won(balance));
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
        account.reserve(Money.won(20_000));

        assertThatThrownBy(() -> account.reserve(Money.won(10_001))).isInstanceOf(IllegalStateException.class);
        assertAmounts(account, 30_000, 20_000);
    }

    @Test
    void confirmMovesReservedAndBalanceTogether() {
        PointAccount account = account(30_000);
        account.reserve(Money.won(20_000));

        account.confirm(Money.won(20_000));

        assertAmounts(account, 10_000, 0);
    }

    @Test
    void releaseAndDebitRespectReservedAmount() {
        PointAccount account = account(30_000);
        account.reserve(Money.won(20_000));

        assertThatThrownBy(() -> account.confirm(Money.won(20_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.release(Money.won(20_001))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> account.debit(Money.won(10_001))).isInstanceOf(IllegalStateException.class);
        assertAmounts(account, 30_000, 20_000);

        account.debit(Money.won(10_000));
        account.release(Money.won(20_000));
        assertAmounts(account, 20_000, 0);
    }
}
