package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.settlement.application.PayoutGroupDetail.Member;
import com.paymentlab.settlement.application.PayoutGroupFacts.PayoutView;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 항목에 적을 금액(4c 설계 5.4). */
class SnapshotAmountsTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);
    private static final BigDecimal RATE = new BigDecimal("0.015000");

    private static PayoutGroupFacts facts(Long ourNet) {
        return new PayoutGroupFacts(new PayoutGroupKey("A", "G-1"),
                new PayoutView(1L, "SCHEDULED", 206_850, 3_150, DAY.plusDays(2)), DAY, true, true, ourNet, "1", RATE,
                0L, DAY.plusDays(1), 1);
    }

    private static Member member(long id, String kind, long requestAmount, boolean counted) {
        return new Member(id, "EXT-" + id, "REQ-" + id, kind, requestAmount, id, id, requestAmount, counted,
                counted ? null : AcquisitionRules.Exclusion.NOT_FIRST);
    }

    @Test
    void pdfExampleSums() {
        SnapshotAmounts amounts = SnapshotAmounts.of(facts(210_000L), List.of(
                member(1, "PURCHASE", 100_000, true), member(2, "PURCHASE", 110_000, true)));

        assertThat(amounts).isEqualTo(new SnapshotAmounts(210_000L, 0L, 210_000L, 3_150L, 210_000L, 206_850L));
        assertThat(amounts.complete()).isTrue();
    }

    @Test
    void uncountedMembersAreNotSummed() {
        SnapshotAmounts amounts = SnapshotAmounts.of(facts(70_000L), List.of(
                member(1, "PURCHASE", 100_000, true), member(2, "REFUND", 30_000, true),
                member(3, "PURCHASE", 50_000, false), member(4, "REFUND", 20_000, false),
                // 대응 청구가 없는 구성 거래는 청구 금액이 없다
                new Member(5, "EXT-5", "REQ-5", "PURCHASE", 1_000, null, null, null, false,
                        AcquisitionRules.Exclusion.NO_REQUEST)));

        assertThat(amounts.purchaseSum()).isEqualTo(100_000L);
        assertThat(amounts.refundSum()).isEqualTo(30_000L);
    }

    @Test
    void kindSumOverflowIsNullEvenWhenNetFits() {
        SnapshotAmounts amounts = SnapshotAmounts.of(facts(0L), List.of(
                member(1, "PURCHASE", Long.MAX_VALUE, true), member(2, "PURCHASE", Long.MAX_VALUE, true),
                member(3, "REFUND", Long.MAX_VALUE, true), member(4, "REFUND", Long.MAX_VALUE, true)));

        assertThat(amounts.purchaseSum()).isNull();
        assertThat(amounts.refundSum()).isNull();
        assertThat(amounts.ourNet()).isZero();
        assertThat(amounts.complete()).isFalse();
    }
}
