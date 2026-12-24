package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobType;
import java.time.LocalDate;

/**
 * 정산 작업 실행 요청.
 *
 * @param scope       결제사 이름. 대사(RECONCILE)는 "*"
 * @param triggeredBy 실행자
 * @param reason      실행 사유
 */
public record JobRequest(JobType type, LocalDate businessDate, String scope, String triggeredBy, String reason) {
}
