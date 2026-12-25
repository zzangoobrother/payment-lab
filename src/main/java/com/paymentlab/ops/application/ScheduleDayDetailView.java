package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.DayPlan;
import java.time.Instant;
import java.util.List;

/**
 * 영업일 행과 지금 유도한 판정. 판정은 조회 시점의 값이라 다음 주기 때와 다를 수 있다.
 *
 * @param unmet    채우지 못한 마감 선행 조건
 * @param prepared 끝나지 않은 마감 회차. 없으면 null. 있으면 후보 수는 평가하지 않아 0이다
 * @param excluded 후보 가운데 제외될 그룹 수
 */
public record ScheduleDayDetailView(ScheduleDayView day, Instant submitDeadline, boolean submitDeadlinePassed,
        List<ProviderSteps> providers, List<String> unmet, DayPlan.PreparedRun prepared, int candidates,
        int included, int excluded, int pendingAdjustments) {

    public record ProviderSteps(String provider, List<Step> steps) {
    }

    /** @param cause 그 상태인 까닭. 없으면 null */
    public record Step(String step, String state, String cause) {
    }
}
