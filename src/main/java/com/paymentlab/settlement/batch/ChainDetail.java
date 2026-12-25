package com.paymentlab.settlement.batch;

import com.paymentlab.settlement.application.ChainRules.StepView;
import com.paymentlab.settlement.application.DayPlan;
import com.paymentlab.settlement.application.RunFailureCode;
import com.paymentlab.settlement.domain.ChainStep;
import com.paymentlab.settlement.domain.JobType;
import com.paymentlab.settlement.domain.StepState;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 영업일 행의 last_detail 요약(4d 설계 5.3 "끝나지 않았을 때"). 결제사 이름, 단계·상태·사유 코드, 건수, 회차 ID만
 * 적고 외부 ID와 금액은 적지 않는다.
 */
final class ChainDetail {

    /** settlement_schedule_day.last_detail의 길이. */
    private static final int MAX_LENGTH = 1000;

    private ChainDetail() {
    }

    /**
     * @param failures      결제사별로 이번 시도에서 실패한 단계의 코드
     * @param preparedRunId 이번 시도가 남긴 미완료 회차. 없으면 null
     * @param dayFailures   이번 시도에서 실패한 영업일 단위 작업(대사, 마감)의 코드. 실행 순이다
     */
    static String of(DayPlan plan, Map<String, Map<ChainStep, RunFailureCode>> failures, Long preparedRunId,
            Map<JobType, RunFailureCode> dayFailures) {
        List<String> parts = new ArrayList<>();
        plan.providers().forEach((provider, steps) -> {
            String unfinished = steps.stream()
                    .filter(view -> view.state() != StepState.DONE)
                    .map(view -> step(provider, view, failures.getOrDefault(provider, Map.of()).get(view.step())))
                    .collect(Collectors.joining(","));
            if (!unfinished.isEmpty()) {
                parts.add(unfinished);
            }
        });
        if (!plan.unmet().isEmpty()) {
            parts.add("unmet=" + plan.unmet().stream().map(Enum::name).collect(Collectors.joining(",")));
        }
        int excluded = plan.candidates() - plan.included();
        if (excluded > 0) {
            parts.add("excluded=" + excluded);
        }
        if (preparedRunId != null) {
            parts.add("prepared=" + preparedRunId);
        }
        if (!dayFailures.isEmpty()) {
            parts.add("failed=" + dayFailures.entrySet().stream()
                    .map(failure -> failure.getKey() + "!" + failure.getValue())
                    .collect(Collectors.joining(",")));
        }
        return truncate(String.join(";", parts));
    }

    /** 넘치면 뒤에서부터 버린다. */
    static String truncate(String detail) {
        return detail.length() <= MAX_LENGTH ? detail : detail.substring(0, MAX_LENGTH);
    }

    private static String step(String provider, StepView view, RunFailureCode failure) {
        StringBuilder text = new StringBuilder(provider).append(':').append(view.step())
                .append('=').append(view.state());
        if (view.cause() != null) {
            text.append('(').append(view.cause()).append(')');
        }
        if (failure != null) {
            text.append('!').append(failure);
        }
        return text.toString();
    }
}
