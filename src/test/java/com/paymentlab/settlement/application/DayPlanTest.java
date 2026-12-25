package com.paymentlab.settlement.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/** 영업일 판정의 순수한 조건(4d 설계 5.3). */
class DayPlanTest {

    /** 단계·선행 조건·회차·후보가 모두 끝남을 가리키는 판정. 대기 중인 조정 수만 다르다. */
    private static DayPlan plan(int pendingAdjustments) {
        return new DayPlan(LocalDate.of(2026, 12, 16), Instant.EPOCH, true, new TreeMap<>(), Set.of(), null, 0, 0,
                pendingAdjustments);
    }

    @Test
    void dayWithPendingAdjustmentIsNotDone() {
        assertThat(plan(0).done()).isTrue();

        assertThat(plan(1).closeNeeded()).isTrue();
        assertThat(plan(1).done()).isFalse();
    }
}
