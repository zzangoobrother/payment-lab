package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 운영 API 오류를 ProblemDetail로 바꾼다. 운영 컨트롤러에만 적용되어 결제 API 응답은 바뀌지 않는다.
 * 요청 값과 예외 원문은 응답에 넣지 않는다.
 */
@RestControllerAdvice(assignableTypes = OpsRecoveryTaskController.class)
public class OpsErrorHandler {

    @ExceptionHandler(OpsException.class)
    ResponseEntity<ProblemDetail> handleOps(OpsException e) {
        return problem(statusOf(e.code()), e.code(), detailOf(e.code()));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    ResponseEntity<ProblemDetail> handleInvalidRequest(Exception e) {
        return problem(HttpStatus.BAD_REQUEST, OpsErrorCode.INVALID_REQUEST, detailOf(OpsErrorCode.INVALID_REQUEST));
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, OpsErrorCode code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code.name());
        return ResponseEntity.status(status).body(body);
    }

    private static String detailOf(OpsErrorCode code) {
        return switch (code) {
            case OPS_UNAUTHORIZED -> "운영 API 인증에 실패했습니다";
            case INVALID_REQUEST -> "요청 형식이 올바르지 않습니다";
            case TASK_NOT_FOUND -> "복구 작업을 찾을 수 없습니다";
            case TASK_IN_PROGRESS -> "처리 중인 복구 작업은 재시도할 수 없습니다";
            case TASK_DONE -> "이미 완료된 복구 작업입니다";
        };
    }

    private static HttpStatus statusOf(OpsErrorCode code) {
        return switch (code) {
            case OPS_UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case TASK_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case TASK_IN_PROGRESS, TASK_DONE -> HttpStatus.CONFLICT;
        };
    }
}
