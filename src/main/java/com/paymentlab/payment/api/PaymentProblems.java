package com.paymentlab.payment.api;

import com.paymentlab.payment.domain.PaymentErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/**
 * 결제 API 오류 응답의 공용 생성 지점. 컨트롤러 예외 처리기와 인증 인터셉터가 같은 본문을 만들도록 한다.
 * 요청 값과 예외 원문은 본문에 넣지 않는다.
 */
final class PaymentProblems {

    private PaymentProblems() {
    }

    static ProblemDetail body(PaymentErrorCode code) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(statusOf(code), detailOf(code));
        body.setProperty("code", code.name());
        return body;
    }

    /** 요청 값이 섞인 서비스 예외 메시지 대신 코드별 고정 문구를 응답한다. */
    private static String detailOf(PaymentErrorCode code) {
        return switch (code) {
            case IDEMPOTENCY_KEY_REQUIRED -> "Idempotency-Key 헤더가 필요합니다";
            case INVALID_REQUEST -> "요청 형식이 올바르지 않습니다";
            case UNSUPPORTED_PAYMENT_METHOD -> "지원하지 않는 결제 수단 구성입니다";
            case ORDER_NOT_FOUND -> "주문을 찾을 수 없습니다";
            case AMOUNT_MISMATCH -> "결제 금액이 주문 금액과 일치하지 않습니다";
            case IDEMPOTENCY_KEY_REUSED -> "같은 Idempotency-Key로 다른 내용의 요청이 이미 처리되었습니다";
            case ORDER_ALREADY_HAS_ACTIVE_PAYMENT -> "이미 진행 중인 결제가 있는 주문입니다";
            case PAYMENT_NOT_FOUND -> "결제를 찾을 수 없습니다";
            case PAYMENT_NOT_CANCELABLE -> "취소할 수 없는 상태의 결제입니다";
            case CANCEL_NOT_SUPPORTED -> "지원하지 않는 결제 구성의 취소입니다";
            case CANCEL_REJECTED -> "결제사가 취소를 거절했습니다";
            case PARTIAL_CANCEL_NOT_SUPPORTED -> "품목을 골라 취소할 수 없는 결제입니다";
            case CANCEL_IN_PROGRESS -> "진행 중인 다른 취소가 있습니다";
            case ITEM_ALREADY_CANCELED -> "이미 취소한 품목이 있습니다";
            case UNKNOWN_ITEM -> "결제에 없는 품목이 있습니다";
            case NOTHING_TO_CANCEL -> "취소할 금액이 없습니다";
            case PROVIDER_UNAVAILABLE -> "결제사를 사용할 수 없습니다";
            case INSUFFICIENT_POINTS -> "사용 가능한 포인트가 부족합니다";
            case UNAUTHENTICATED -> "호출자 인증에 실패했습니다";
        };
    }

    private static HttpStatus statusOf(PaymentErrorCode code) {
        return switch (code) {
            case IDEMPOTENCY_KEY_REQUIRED, INVALID_REQUEST, UNSUPPORTED_PAYMENT_METHOD -> HttpStatus.BAD_REQUEST;
            case ORDER_NOT_FOUND, PAYMENT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AMOUNT_MISMATCH, CANCEL_REJECTED, INSUFFICIENT_POINTS, UNKNOWN_ITEM, NOTHING_TO_CANCEL ->
                    HttpStatus.UNPROCESSABLE_CONTENT;
            case IDEMPOTENCY_KEY_REUSED, ORDER_ALREADY_HAS_ACTIVE_PAYMENT, PAYMENT_NOT_CANCELABLE,
                    CANCEL_NOT_SUPPORTED, PARTIAL_CANCEL_NOT_SUPPORTED, CANCEL_IN_PROGRESS, ITEM_ALREADY_CANCELED ->
                    HttpStatus.CONFLICT;
            case PROVIDER_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
            case UNAUTHENTICATED -> HttpStatus.UNAUTHORIZED;
        };
    }
}
