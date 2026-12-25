package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

/** 회차의 상태 전이(PREPARED → CLOSED·ABORTED만). */
class SettlementRunTest {

    private static final Instant NOW = Instant.parse("2026-12-17T01:00:00Z");

    private static SettlementRun prepared() {
        return SettlementRun.prepare(LocalDate.of(2026, 12, 16), 1, "1", "ops", "마감", NOW);
    }

    @Test
    void preparedRunClosesOrAbortsOnlyOnce() {
        SettlementRun closed = prepared();
        assertThat(closed.status()).isEqualTo(SettlementRunStatus.PREPARED);
        closed.close("a".repeat(64), 2, NOW.plusSeconds(1));

        assertThat(closed.status()).isEqualTo(SettlementRunStatus.CLOSED);
        assertThat(closed.snapshotHash()).isEqualTo("a".repeat(64));
        assertThat(closed.itemCount()).isEqualTo(2);
        assertThat(closed.closedAt()).isEqualTo(NOW.plusSeconds(1));
        assertThatThrownBy(() -> closed.close("b".repeat(64), 3, NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> closed.abort("ops", "포기", NOW)).isInstanceOf(IllegalStateException.class);
        assertThat(closed.snapshotHash()).isEqualTo("a".repeat(64));

        SettlementRun aborted = prepared();
        aborted.abort("ops-2", "포기", NOW.plusSeconds(2));

        assertThat(aborted.status()).isEqualTo(SettlementRunStatus.ABORTED);
        assertThat(aborted.abortedBy()).isEqualTo("ops-2");
        assertThat(aborted.abortReason()).isEqualTo("포기");
        assertThat(aborted.abortedAt()).isEqualTo(NOW.plusSeconds(2));
        assertThatThrownBy(() -> aborted.close("a".repeat(64), 1, NOW)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> aborted.abort("ops", "다시", NOW)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void excludedTargetIsNeverProcessed() {
        SettlementRunTarget excluded = SettlementRunTarget.group(1L,
                new com.paymentlab.settlement.application.PayoutGroupKey("A", "G-1"), TargetDisposition.EXCLUDED,
                ExclusionReason.OPEN_ISSUE, 1, 0);
        assertThatThrownBy(excluded::markProcessed).isInstanceOf(IllegalStateException.class);
        assertThat(excluded.processed()).isFalse();

        SettlementRunTarget included = SettlementRunTarget.group(1L,
                new com.paymentlab.settlement.application.PayoutGroupKey("A", "G-2"), TargetDisposition.INCLUDED,
                null, 0, 1);
        assertThat(included.processed()).isFalse();
        assertThat(included.sourceRef()).isEqualTo("PAYOUT:A:G-2");
        included.markProcessed();
        assertThat(included.processed()).isTrue();
    }
}
