package com.paymentlab.payment.api;

import com.paymentlab.payment.domain.PaymentErrorCode;
import com.paymentlab.payment.domain.PaymentException;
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

    @ExceptionHandler(PaymentException.class)
    ResponseEntity<ProblemDetail> handlePayment(PaymentException e) {
        return problem(e.code());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> handleInvalidRequest(Exception e) {
        return problem(PaymentErrorCode.INVALID_REQUEST);
    }

    private static ResponseEntity<ProblemDetail> problem(PaymentErrorCode code) {
        ProblemDetail body = PaymentProblems.body(code);
        return ResponseEntity.status(body.getStatus()).body(body);
    }
}
