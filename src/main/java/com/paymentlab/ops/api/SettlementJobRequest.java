package com.paymentlab.ops.api;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 정산 작업 실행 요청. 값의 검증은 서비스가 한다. provider는 대사(RECONCILE)면 생략한다.
 * async는 생략하거나 null이면 거짓이다.
 */
public record SettlementJobRequest(String jobType, String businessDate, String provider, String reason,
        @JsonDeserialize(using = StrictBooleanDeserializer.class) Boolean async) {
}
