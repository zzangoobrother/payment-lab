package com.paymentlab.settlement.application;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 대사 한 번의 기준값.
 *
 * @param businessDate 대사하는 영업일 D
 * @param today        지금이 속한 영업일. 기한 경과 판정에 쓴다
 * @param now          대사를 시작한 시각
 */
public record ReconcileScope(LocalDate businessDate, LocalDate today, Instant now, RunContext run) {
}
