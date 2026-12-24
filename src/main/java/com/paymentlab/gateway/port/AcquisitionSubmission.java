package com.paymentlab.gateway.port;

import java.time.LocalDate;

/**
 * 매입 청구 한 건.
 *
 * @param kind            PURCHASE 또는 REFUND
 * @param originalExtTxId 원승인의 외부 거래 ID
 * @param cancelExtTxId   취소의 외부 거래 ID. PURCHASE면 null
 * @param businessDate    청구의 영업일
 */
public record AcquisitionSubmission(String provider, String requestId, String kind, String originalExtTxId,
        String cancelExtTxId, long amount, String merchantId, LocalDate businessDate) {
}
