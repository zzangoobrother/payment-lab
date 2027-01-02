package com.paymentlab.ops.application;

import java.time.Instant;

/** 운영 API가 보여 주는 결제 이벤트. 본문(금액 포함)은 싣지 않는다. lastResult와 sentAt은 없으면 null이다. */
public record OutboxEventView(long id, String eventId, long paymentId, int sequence, String type, String state,
        int attemptCount, String lastResult, Instant createdAt, Instant sentAt) {
}
