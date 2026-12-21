package com.paymentlab.payment.application;

import java.time.Instant;

/**
 * 잠근 조회 작업의 상태와 선점(lease) 만료 시각. leaseUntil이 null이면 선점된 적이 없거나 해제된 작업이다.
 * 결제사 우회처럼 "작업자가 이 작업을 잡고 있는가"를 판정해야 하는 호출자가 쓴다.
 */
public record InquiryTaskLease(InquiryTaskState state, Instant leaseUntil) {
}
