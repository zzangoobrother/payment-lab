package com.paymentlab.payment.application;

import java.time.Instant;

/** 우회 TX2'가 커밋한 새 시도. 호출자는 이 값으로 다음 결제사에 승인 요청을 보낸다. */
public record FailoverStart(long attemptId, String merchantRequestId, Instant createdAt) {
}
