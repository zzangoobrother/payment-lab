package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 운영 API 오류를 ProblemDetail로 바꾼다. 운영 컨트롤러에만 적용되어 결제 API 응답은 바뀌지 않는다.
 * 요청 값과 예외 원문은 응답에 넣지 않는다.
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {OpsRecoveryTaskController.class, OpsPointController.class})
public class OpsErrorHandler {

    @ExceptionHandler(OpsException.class)
    ResponseEntity<ProblemDetail> handleOps(OpsException e) {
        return problem(e.code());
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class,
            HttpMessageNotReadableException.class, MethodArgumentNotValidException.class})
    ResponseEntity<ProblemDetail> handleInvalidRequest(Exception e) {
        return problem(OpsErrorCode.INVALID_REQUEST);
    }

    private static ResponseEntity<ProblemDetail> problem(OpsErrorCode code) {
        return ResponseEntity.status(OpsProblems.statusOf(code)).body(OpsProblems.body(code));
    }
}
