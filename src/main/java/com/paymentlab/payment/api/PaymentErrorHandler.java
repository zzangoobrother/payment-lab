package com.paymentlab.payment.api;

import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 오류를 ProblemDetail(RFC 9457)로 바꾼다.
 * 요청 본문·거부된 값·예외 원문 메시지는 authToken 등이 섞일 수 있어 응답과 로그에 넣지 않는다.
 */
@RestControllerAdvice
public class PaymentErrorHandler {

    private static final String INVALID_REQUEST_DETAIL = "요청 형식이 올바르지 않습니다";

    @ExceptionHandler(PaymentException.class)
    ResponseEntity<ProblemDetail> handlePayment(PaymentException e) {
        return problem(statusOf(e.code()), e.code(), detailOf(e.code()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> handleInvalidRequest(Exception e) {
        return problem(HttpStatus.BAD_REQUEST, PaymentErrorCode.INVALID_REQUEST, INVALID_REQUEST_DETAIL);
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, PaymentErrorCode code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code.name());
        return ResponseEntity.status(status).body(body);
    }

    /** 요청 값이 섞인 서비스 예외 메시지 대신 코드별 고정 문구를 응답한다. */
    private static String detailOf(PaymentErrorCode code) {
        return switch (code) {
            case IDEMPOTENCY_KEY_REQUIRED -> "Idempotency-Key 헤더가 필요합니다";
            case INVALID_REQUEST -> INVALID_REQUEST_DETAIL;
            case UNSUPPORTED_PAYMENT_METHOD -> "지원하지 않는 결제 수단 구성입니다";
            case ORDER_NOT_FOUND -> "주문을 찾을 수 없습니다";
            case AMOUNT_MISMATCH -> "결제 금액이 주문 금액과 일치하지 않습니다";
            case IDEMPOTENCY_KEY_REUSED -> "같은 Idempotency-Key로 다른 내용의 요청이 이미 처리되었습니다";
            case ORDER_ALREADY_HAS_ACTIVE_PAYMENT -> "이미 진행 중인 결제가 있는 주문입니다";
            case PAYMENT_NOT_FOUND -> "결제를 찾을 수 없습니다";
            case PAYMENT_NOT_CANCELABLE -> "취소할 수 없는 상태의 결제입니다";
            case CANCEL_NOT_SUPPORTED -> "지원하지 않는 결제 구성의 취소입니다";
            case CANCEL_REJECTED -> "결제사가 취소를 거절했습니다";
            case PROVIDER_UNAVAILABLE -> "결제사를 사용할 수 없습니다";
            case INSUFFICIENT_POINTS -> "사용 가능한 포인트가 부족합니다";
        };
    }

    private static HttpStatus statusOf(PaymentErrorCode code) {
        return switch (code) {
            case IDEMPOTENCY_KEY_REQUIRED, INVALID_REQUEST, UNSUPPORTED_PAYMENT_METHOD -> HttpStatus.BAD_REQUEST;
            case ORDER_NOT_FOUND, PAYMENT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AMOUNT_MISMATCH, CANCEL_REJECTED, INSUFFICIENT_POINTS -> HttpStatus.UNPROCESSABLE_CONTENT;
            case IDEMPOTENCY_KEY_REUSED, ORDER_ALREADY_HAS_ACTIVE_PAYMENT, PAYMENT_NOT_CANCELABLE,
                    CANCEL_NOT_SUPPORTED -> HttpStatus.CONFLICT;
            case PROVIDER_UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }
}
