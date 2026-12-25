package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

/**
 * 정산 작업 실행 기록 응답.
 *
 * @param summary       마지막으로 커밋된 처리 건수. 기록된 것이 없으면 빈 객체
 * @param finishedAt    실행 중이면 null
 * @param failureCode   실패한 실행의 코드. FAILED가 아니면 null
 * @param failureDetail 실패한 파일들의 요약. 없으면 null
 * @param leaseExpired  조회 시점에 RUNNING이고 lease가 지났으면 참. 관찰일 뿐 끝났다는 확정이 아니다
 */
public record SettlementJobRunView(long id, String jobType, LocalDate businessDate, String scope, String status,
        String triggeredBy, String reason, Map<String, Long> summary, Instant startedAt, Instant finishedAt,
        String failureCode, String failureDetail, boolean leaseExpired) {
}
