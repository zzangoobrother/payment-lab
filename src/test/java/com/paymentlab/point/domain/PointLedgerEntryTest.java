package com.paymentlab.point.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PointLedgerEntryTest {

    private static final Instant NOW = Instant.parse("2026-12-16T01:00:00Z");
    private static final Money AMOUNT = Money.won(700);

    private static void assertEntry(PointLedgerEntry entry, PointLedgerAction action, long delta, String refType,
            String refId) {
        assertThat(entry.action()).isEqualTo(action);
        assertThat(entry.signedDelta()).isEqualTo(delta);
        assertThat(entry.refType()).isEqualTo(refType);
        assertThat(entry.refId()).isEqualTo(refId);
    }

    @Test
    void signedDeltaFollowsAction() {
        assertEntry(PointLedgerEntry.earn(1L, AMOUNT, "earn-1", NOW), PointLedgerAction.EARN, 700, "EARN", "earn-1");
        assertEntry(PointLedgerEntry.use(1L, AMOUNT, 11L, NOW), PointLedgerAction.USE, -700, "PAYMENT_LEG", "11");
    }

    @Test
    void zeroAmountIsRejected() {
        assertThatThrownBy(() -> PointLedgerEntry.use(1L, Money.ZERO, 11L, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cancelRestoreEntriesReferTheCancelAndRestoreLot() {
        assertEntry(PointLedgerEntry.cancelRestored(1L, AMOUNT, 31L, NOW), PointLedgerAction.RESTORE, 700,
                "PAYMENT_CANCEL", "31");
        assertEntry(PointLedgerEntry.expireCancelRestored(1L, AMOUNT, 41L, NOW), PointLedgerAction.EXPIRE, -700,
                "CANCEL_RESTORE", "41");
    }
}
