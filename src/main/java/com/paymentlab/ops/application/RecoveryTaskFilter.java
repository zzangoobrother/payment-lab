package com.paymentlab.ops.application;

import com.paymentlab.recovery.domain.RecoveryOutcome;
import com.paymentlab.recovery.domain.RecoveryTaskState;
import java.time.Instant;
import java.util.Set;

/**
 * 복구 작업 목록 조건. 비어 있거나 null인 조건은 적용하지 않는다.
 *
 * @param states   작업 상태(여러 개 가능)
 * @param taskType 작업 유형
 * @param outcome  마지막 조회 결과
 * @param from     created_at 하한(이상)
 * @param to       created_at 상한(미만)
 */
public record RecoveryTaskFilter(Set<RecoveryTaskState> states, String taskType, RecoveryOutcome outcome,
        Instant from, Instant to) {
}
