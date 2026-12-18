package com.paymentlab.gateway.port;

import java.time.Instant;

/**
 * 결제사 승인 결과 조회 요청. requestedAt은 승인 요청 때 보낸 값(Attempt 생성 시각)과 같아야 한다.
 */
public record InquiryRequest(String provider, String merchantRequestId, Instant requestedAt) {}
