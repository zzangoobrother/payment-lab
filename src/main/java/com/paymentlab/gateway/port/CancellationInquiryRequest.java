package com.paymentlab.gateway.port;

import java.time.Instant;

/**
 * 결제사 취소 결과 조회 요청. merchantRequestId는 조회할 취소 시도의 요청 ID다.
 */
public record CancellationInquiryRequest(String provider, String merchantRequestId, String originalExtTxId,
        Instant requestedAt) {}
