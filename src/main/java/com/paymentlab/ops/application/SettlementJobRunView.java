package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/**
 * 정산 작업 실행 기록 응답.
 *
 * @param summary    마지막으로 커밋된 처리 건수. 기록된 것이 없으면 빈 객체
 * @param finishedAt 실행 중이면 null
 */
public record SettlementJobRunView(long id, String jobType, LocalDate businessDate, String scope, String status,
        String triggeredBy, String reason, Map<String, Long> summary, Instant startedAt, Instant finishedAt) {
}
