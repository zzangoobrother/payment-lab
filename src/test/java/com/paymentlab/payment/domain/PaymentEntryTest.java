package com.paymentlab.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paymentlab.shared.money.Money;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class PaymentEntryTest {

    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private static PaymentAttempt sending() {
        return PaymentAttempt.authorizeSending(10L, 1, "MOCKPG", "mr-1", Money.won(80000), "2026-12-20.1", NOW);
    }

    @Test
    void derivesSourceRefFromSuccessfulAttempt() {
        PaymentAttempt attempt = sending();
        ReflectionTestUtils.setField(attempt, "id", 100L);
        attempt.markSucceeded("tx-1", NOW);

        PaymentEntry entry = PaymentEntry.authorized(attempt, NOW);

        assertThat(entry.sourceRef()).isEqualTo("MOCKPG:tx-1");
        assertThat(entry.legId()).isEqualTo(10L);
        assertThat(entry.attemptId()).isEqualTo(100L);
        assertThat(entry.amount()).isEqualTo(Money.won(80000));
        assertThat(entry.action()).isEqualTo("AUTHORIZE");
    }

    @Test
    void rejectsUnsuccessfulAttempt() {
        PaymentAttempt attempt = sending();
        ReflectionTestUtils.setField(attempt, "id", 100L);
        assertThatThrownBy(() -> PaymentEntry.authorized(attempt, NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsUnsavedAttempt() {
        PaymentAttempt attempt = sending();
        attempt.markSucceeded("tx-1", NOW);
        assertThatThrownBy(() -> PaymentEntry.authorized(attempt, NOW))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void canceledEntryOnlyFromSucceededCancelAttempt() {
        PaymentAttempt cancel = PaymentAttempt.cancelSending(10L, 2, "A", "mr-c1", Money.won(80000), NOW);
        ReflectionTestUtils.setField(cancel, "id", 200L);
        // 아직 SENDING
        assertThatThrownBy(() -> PaymentEntry.canceled(cancel, null, NOW)).isInstanceOf(IllegalStateException.class);
        cancel.markSucceeded("cx-1", NOW);

        PaymentEntry entry = PaymentEntry.canceled(cancel, null, NOW);
        assertThat(entry.action()).isEqualTo("CANCEL");
        assertThat(entry.sourceRef()).isEqualTo("CANCEL:A:cx-1");
        assertThat(entry.legId()).isEqualTo(10L);
        assertThat(entry.attemptId()).isEqualTo(200L);
        assertThat(entry.amount()).isEqualTo(Money.won(80000));

        // 저장되지 않은(id 없는) 취소 Attempt
        PaymentAttempt unsaved = PaymentAttempt.cancelSending(10L, 2, "A", "mr-c2", Money.won(80000), NOW);
        unsaved.markSucceeded("cx-2", NOW);
        assertThatThrownBy(() -> PaymentEntry.canceled(unsaved, null, NOW)).isInstanceOf(IllegalStateException.class);

        // 승인 Attempt
        PaymentAttempt authorize = sending();
        ReflectionTestUtils.setField(authorize, "id", 100L);
        authorize.markSucceeded("tx-1", NOW);
        assertThatThrownBy(() -> PaymentEntry.canceled(authorize, null, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void authorizedEntryOnlyFromAuthorizeAttempt() {
        PaymentAttempt cancel = PaymentAttempt.cancelSending(10L, 2, "A", "mr-c1", Money.won(80000), NOW);
        ReflectionTestUtils.setField(cancel, "id", 200L);
        cancel.markSucceeded("cx-1", NOW);
        assertThatThrownBy(() -> PaymentEntry.authorized(cancel, NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void pointEntriesUsePointSourceRefs() {
        PaymentEntry used = PaymentEntry.pointUsed(7L, Money.won(20000), NOW);
        assertThat(used.action()).isEqualTo("AUTHORIZE");
        assertThat(used.sourceRef()).isEqualTo("POINT:USE:7");
        assertThat(used.legId()).isEqualTo(7L);
        assertThat(used.attemptId()).isNull();
        assertThat(used.amount()).isEqualTo(Money.won(20000));

        PaymentEntry restored = PaymentEntry.pointRestored(7L, 31L, Money.won(20000), NOW);
        assertThat(restored.action()).isEqualTo("CANCEL");
        assertThat(restored.sourceRef()).isEqualTo("POINT:RESTORE:7:31");
        assertThat(restored.attemptId()).isNull();

        assertThatThrownBy(() -> PaymentEntry.pointUsed(7L, Money.ZERO, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PaymentEntry.pointRestored(7L, 31L, null, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pointRefHelpersMatchFactories() {
        assertThat(PaymentEntry.pointUseRef(7L)).isEqualTo("POINT:USE:7")
                .isEqualTo(PaymentEntry.pointUsed(7L, Money.won(20000), NOW).sourceRef());
        assertThat(PaymentEntry.pointRestoreRef(7L, 31L)).isEqualTo("POINT:RESTORE:7:31")
                .isEqualTo(PaymentEntry.pointRestored(7L, 31L, Money.won(20000), NOW).sourceRef());
    }

    @Test
    void cancelEntriesCarryTheCancelId() {
        PaymentAttempt cancel = PaymentAttempt.cancelSending(10L, 2, "A", "mr-c1", Money.won(30_000), NOW);
        ReflectionTestUtils.setField(cancel, "id", 200L);
        cancel.markSucceeded("cx-1", NOW);

        assertThat(PaymentEntry.canceled(cancel, 31L, NOW).cancelId()).isEqualTo(31L);
        // 보상 취소는 취소 건이 없다
        assertThat(PaymentEntry.canceled(cancel, null, NOW).cancelId()).isNull();

        PaymentEntry restored = PaymentEntry.pointRestored(7L, 31L, Money.won(20_000), NOW);
        assertThat(restored.cancelId()).isEqualTo(31L);
        assertThat(restored.action()).isEqualTo("CANCEL");
        assertThat(restored.sourceRef()).isEqualTo("POINT:RESTORE:7:31")
                .isEqualTo(PaymentEntry.pointRestoreRef(7L, 31L));
        assertThatThrownBy(() -> PaymentEntry.pointRestored(7L, 31L, Money.ZERO, NOW))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
