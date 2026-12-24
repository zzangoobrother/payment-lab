package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import java.time.LocalDate;
import java.util.Map;

/** 성공으로 끝난 실행의 요약. */
public record JobRunSummary(long runId, JobType jobType, LocalDate businessDate, String scope, JobRunStatus status,
        Map<String, Long> counts) {
}
