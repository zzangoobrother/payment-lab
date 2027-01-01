package com.orderlab.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/**
 * 오류 응답(application/problem+json)의 공용 생성 지점. 예외 처리기와 인증 인터셉터가 같은 본문을 만든다.
 * 요청 값과 예외 원문은 본문에 넣지 않는다.
 */
public final class Problems {

    public enum Code {
        UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "인증에 실패했습니다"),
        INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
        AMOUNT_MISMATCH(HttpStatus.UNPROCESSABLE_CONTENT, "품목 금액이 주문 금액과 맞지 않습니다"),
        ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "주문을 찾을 수 없습니다"),
        ORDER_CONFLICT(HttpStatus.CONFLICT, "같은 주문 번호가 다른 내용으로 이미 있습니다"),
        REGISTRATION_REJECTED(HttpStatus.CONFLICT, "결제가 주문 등록을 거절했습니다. 새 주문 번호로 주문하세요"),
        PAYMENT_REGISTRATION_PENDING(HttpStatus.SERVICE_UNAVAILABLE,
                "결제에 주문을 등록하지 못했습니다. 같은 요청을 다시 보내세요"),
        INVALID_EVENT(HttpStatus.BAD_REQUEST, "이벤트 형식이 올바르지 않습니다"),
        SEQUENCE_GAP(HttpStatus.CONFLICT, "앞 순번의 이벤트가 아직 반영되지 않았습니다"),
        EVENT_REJECTED(HttpStatus.UNPROCESSABLE_CONTENT, "이벤트가 주문과 맞지 않습니다");

        private final HttpStatus status;
        private final String detail;

        Code(HttpStatus status, String detail) {
            this.status = status;
            this.detail = detail;
        }
    }

    private Problems() {
    }

    public static ProblemDetail body(Code code) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(code.status, code.detail);
        body.setProperty("code", code.name());
        return body;
    }
}
