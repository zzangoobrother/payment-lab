package com.paymentlab.settlement.application;

/**
 * 승인 대사의 단위(설계 5.7).
 *
 * @param kind      AUTH 또는 CANCEL
 * @param requestId 승인은 merchant_request_id, 취소는 취소 요청 ID
 */
public record AuthKey(String provider, String kind, String requestId) {
}
