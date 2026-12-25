package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.JobRunStatus;
import com.paymentlab.settlement.domain.JobType;
import java.time.LocalDate;
import java.util.Map;

/** 실행의 요약. 동기 실행은 성공으로 끝난 것이고, 비동기 실행은 시작만 한 RUNNING(빈 건수)이다. */
public record JobRunSummary(long runId, JobType jobType, LocalDate businessDate, String scope, JobRunStatus status,
        Map<String, Long> counts) {
}
