package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 유형별 처리 구분(설계 5.7). */
class IssueTypeTest {

    @Test
    void everyTypeHasExactlyOneHandling() {
        assertThat(typesOf(IssueHandling.AUTO)).containsExactlyInAnyOrder(
                IssueType.INTERNAL_MISSING, IssueType.EXTERNAL_MISSING, IssueType.NOT_ACQUIRED,
                IssueType.SOURCE_FILE_MISSING, IssueType.PAYOUT_MISSING, IssueType.PAYOUT_UNVERIFIED,
                IssueType.NOT_DEPOSITED, IssueType.DEPOSIT_SHORT, IssueType.UNMATCHED_DEPOSIT);
        assertThat(typesOf(IssueHandling.MANUAL)).containsExactlyInAnyOrder(
                IssueType.DUPLICATE_EXTERNAL, IssueType.AMOUNT_MISMATCH, IssueType.EXTERNAL_ID_MISMATCH,
                IssueType.ACQUISITION_REJECTED, IssueType.UNEXPECTED_ACQUISITION,
                IssueType.ACQUISITION_KIND_MISMATCH, IssueType.ACQUISITION_AMOUNT_MISMATCH,
                IssueType.ACQUISITION_LATE, IssueType.DUPLICATE_ACQUISITION, IssueType.ORPHAN_POINT_RESERVATION,
                IssueType.SOURCE_CONFLICT, IssueType.ACQUISITION_ORIGINAL_MISMATCH,
                IssueType.PAYOUT_GROSS_MISMATCH, IssueType.FEE_MISMATCH, IssueType.NEGATIVE_PAYOUT,
                IssueType.PAYOUT_HELD, IssueType.DEPOSIT_OVER);
    }

    private static List<IssueType> typesOf(IssueHandling handling) {
        return Arrays.stream(IssueType.values()).filter(type -> type.handling() == handling).toList();
    }
}
