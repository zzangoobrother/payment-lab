package com.paymentlab.ops.application;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 일별 체인의 영업일 행 응답.
 *
 * @param lastAttemptAt 시도한 적이 없으면 null
 * @param lastDetail    마지막 시도에서 끝나지 않은 것의 요약. 없으면 null
 * @param finishedAt    OPEN이면 null
 */
public record ScheduleDayView(LocalDate businessDate, String status, int attempts, Instant nextAttemptAt,
        Instant lastAttemptAt, String lastDetail, Instant openedAt, Instant finishedAt) {
}
