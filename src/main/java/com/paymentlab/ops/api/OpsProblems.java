package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/**
 * 운영 API 오류 응답의 공용 생성 지점. 컨트롤러 예외 처리기와 인증 인터셉터가 같은 본문을 만들도록 한다.
 * 요청 값과 예외 원문은 본문에 넣지 않는다.
 */
final class OpsProblems {

    private OpsProblems() {
    }

    static ProblemDetail body(OpsErrorCode code) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(statusOf(code), detailOf(code));
        body.setProperty("code", code.name());
        return body;
    }

    static HttpStatus statusOf(OpsErrorCode code) {
        return switch (code) {
            case OPS_UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case INVALID_REQUEST, SOURCE_FILE_REJECTED -> HttpStatus.BAD_REQUEST;
            case TASK_NOT_FOUND, ISSUE_NOT_FOUND, PAYOUT_GROUP_NOT_FOUND, ADJUSTMENT_NOT_FOUND,
                    SETTLEMENT_CLOSE_NOT_FOUND, SETTLEMENT_ITEM_NOT_FOUND,
                    SETTLEMENT_JOB_RUN_NOT_FOUND, SCHEDULE_DAY_NOT_FOUND,
                    SOURCE_FILE_NOT_FOUND, OUTBOX_EVENT_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case TASK_IN_PROGRESS, TASK_DONE, OPS_RETRY_NOT_ALLOWED, EARN_REF_CONFLICT, SETTLEMENT_JOB_RUNNING,
                    FEE_POLICY_VERSION_CONFLICT, ISSUE_NOT_OPEN, SETTLEMENT_CLOSE_IN_PROGRESS,
                    SETTLEMENT_CLOSE_NOT_READY, SETTLEMENT_CLOSE_NOT_ABORTABLE, ADJUSTMENT_REF_CONFLICT,
                    SETTLEMENT_RUN_LOST, SOURCE_FILE_ALREADY_LOADED, OUTBOX_EVENT_PENDING -> HttpStatus.CONFLICT;
            case POINT_BALANCE_LIMIT_EXCEEDED -> HttpStatus.UNPROCESSABLE_CONTENT;
            case SETTLEMENT_SOURCE_UNAVAILABLE, SETTLEMENT_PROVIDER_UNRESPONSIVE -> HttpStatus.BAD_GATEWAY;
            case SETTLEMENT_ASYNC_BUSY -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    }

    static String detailOf(OpsErrorCode code) {
        return switch (code) {
            case OPS_UNAUTHORIZED -> "운영 API 인증에 실패했습니다";
            case INVALID_REQUEST -> "요청 형식이 올바르지 않습니다";
            case TASK_NOT_FOUND -> "복구 작업을 찾을 수 없습니다";
            case TASK_IN_PROGRESS -> "처리 중인 복구 작업은 재시도할 수 없습니다";
            case TASK_DONE -> "이미 완료된 복구 작업입니다";
            case OPS_RETRY_NOT_ALLOWED -> "재시도할 수 없는 복구 작업입니다";
            case EARN_REF_CONFLICT -> "같은 earnRef가 다른 내용으로 이미 적립되었습니다";
            case POINT_BALANCE_LIMIT_EXCEEDED -> "포인트 잔액 한도를 넘는 적립입니다";
            case SETTLEMENT_JOB_RUNNING -> "배타 관계인 정산 작업이 실행 중입니다";
            case SETTLEMENT_ASYNC_BUSY -> "비동기 실행의 여유가 없습니다. 잠시 뒤 다시 요청하세요";
            case SETTLEMENT_JOB_RUN_NOT_FOUND -> "정산 작업 실행 기록을 찾을 수 없습니다";
            case SCHEDULE_DAY_NOT_FOUND -> "일별 체인의 영업일을 찾을 수 없습니다";
            case SETTLEMENT_RUN_LOST -> "실행이 중단 처리돼 작업을 끝내지 못했습니다. 실행 기록을 확인하고 다시 실행하세요";
            case SETTLEMENT_PROVIDER_UNRESPONSIVE -> "결제사가 연속으로 응답하지 않아 매입 청구를 멈췄습니다";
            case SETTLEMENT_CLOSE_IN_PROGRESS -> "끝나지 않은 마감 회차가 있습니다";
            case SETTLEMENT_CLOSE_NOT_READY -> "마감의 선행 조건을 채우지 못했습니다";
            case SETTLEMENT_CLOSE_NOT_FOUND -> "마감 회차를 찾을 수 없습니다";
            case SETTLEMENT_CLOSE_NOT_ABORTABLE -> "PREPARED 회차만 포기할 수 있습니다";
            case SETTLEMENT_SOURCE_UNAVAILABLE -> "결제사에서 원천 파일을 받지 못했습니다";
            case SOURCE_FILE_REJECTED -> "원천 파일이 검증을 통과하지 못했습니다";
            case SOURCE_FILE_NOT_FOUND -> "원천 파일을 찾을 수 없습니다";
            case SOURCE_FILE_ALREADY_LOADED -> "이미 적재한 원천 파일입니다";
            case ISSUE_NOT_FOUND -> "대사 이슈를 찾을 수 없습니다";
            case ISSUE_NOT_OPEN -> "OPEN 상태의 이슈만 종결할 수 있습니다";
            case ADJUSTMENT_NOT_FOUND -> "조정을 찾을 수 없습니다";
            case ADJUSTMENT_REF_CONFLICT -> "같은 adjustmentRef가 다른 내용으로 이미 기록되었습니다";
            case SETTLEMENT_ITEM_NOT_FOUND -> "확정한 정산 항목을 찾을 수 없습니다";
            case PAYOUT_GROUP_NOT_FOUND -> "지급 그룹을 찾을 수 없습니다";
            case FEE_POLICY_VERSION_CONFLICT -> "같은 버전이 다른 내용으로 이미 등록되었습니다";
            case OUTBOX_EVENT_NOT_FOUND -> "결제 이벤트를 찾을 수 없습니다";
            case OUTBOX_EVENT_PENDING -> "보내기를 기다리는 결제 이벤트는 재전송할 수 없습니다";
        };
    }
}
