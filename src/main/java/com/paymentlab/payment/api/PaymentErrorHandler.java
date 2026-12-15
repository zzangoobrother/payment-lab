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

/**
 * 오류를 ProblemDetail(RFC 9457)로 바꾼다.
 * 요청 본문·거부된 값·예외 원문 메시지는 authToken 등이 섞일 수 있어 응답과 로그에 넣지 않는다.
 */
@RestControllerAdvice
public class PaymentErrorHandler {

    private static final String INVALID_REQUEST_DETAIL = "요청 형식이 올바르지 않습니다";

    @ExceptionHandler(PaymentException.class)
    ResponseEntity<ProblemDetail> handlePayment(PaymentException e) {
        return problem(statusOf(e.code()), e.code(), e.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class})
    ResponseEntity<ProblemDetail> handleInvalidRequest(Exception e) {
        return problem(HttpStatus.BAD_REQUEST, PaymentErrorCode.INVALID_REQUEST, INVALID_REQUEST_DETAIL);
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, PaymentErrorCode code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code.name());
        return ResponseEntity.status(status).body(body);
    }

    private static HttpStatus statusOf(PaymentErrorCode code) {
        return switch (code) {
            case IDEMPOTENCY_KEY_REQUIRED, INVALID_REQUEST, UNSUPPORTED_PAYMENT_METHOD -> HttpStatus.BAD_REQUEST;
            case ORDER_NOT_FOUND, PAYMENT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case AMOUNT_MISMATCH -> HttpStatus.UNPROCESSABLE_CONTENT;
            case IDEMPOTENCY_KEY_REUSED, ORDER_ALREADY_HAS_ACTIVE_PAYMENT -> HttpStatus.CONFLICT;
        };
    }
}
