package com.paymentlab.ops.api;

import com.paymentlab.ops.application.OpsErrorCode;
import com.paymentlab.ops.application.OpsException;
import com.paymentlab.settlement.application.AcquisitionSubmitHaltedException;
import com.paymentlab.settlement.application.AdjustmentNotFoundException;
import com.paymentlab.settlement.application.AdjustmentRefConflictException;
import com.paymentlab.settlement.application.IssueNotFoundException;
import com.paymentlab.settlement.application.IssueNotOpenException;
import com.paymentlab.settlement.application.RunLostException;
import com.paymentlab.settlement.application.SettlementAsyncBusyException;
import com.paymentlab.settlement.application.SettlementCloseInProgressException;
import com.paymentlab.settlement.application.SettlementCloseNotAbortableException;
import com.paymentlab.settlement.application.SettlementCloseNotFoundException;
import com.paymentlab.settlement.application.SettlementCloseNotReadyException;
import com.paymentlab.settlement.application.SettlementItemNotFoundException;
import com.paymentlab.settlement.application.SettlementJobRunningException;
import com.paymentlab.settlement.application.SettlementSourceUnavailableException;
import com.paymentlab.settlement.application.SourceFileAlreadyLoadedException;
import com.paymentlab.settlement.application.SourceFileNotFoundException;
import com.paymentlab.settlement.application.SourceFileRejectedException;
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
@RestControllerAdvice(assignableTypes = {OpsRecoveryTaskController.class, OpsPointController.class,
        OpsSettlementController.class, OpsSettlementCloseController.class, OpsSettlementScheduleController.class,
        OpsOutboxController.class})
public class OpsErrorHandler {

    @ExceptionHandler(OpsException.class)
    ResponseEntity<ProblemDetail> handleOps(OpsException e) {
        return problem(e.code());
    }

    @ExceptionHandler(SettlementJobRunningException.class)
    ResponseEntity<ProblemDetail> handleJobRunning(SettlementJobRunningException e) {
        return problem(OpsErrorCode.SETTLEMENT_JOB_RUNNING);
    }

    @ExceptionHandler(SettlementAsyncBusyException.class)
    ResponseEntity<ProblemDetail> handleAsyncBusy(SettlementAsyncBusyException e) {
        return problem(OpsErrorCode.SETTLEMENT_ASYNC_BUSY);
    }

    /** 운영자가 실행 기록을 확인할 수 있게 실행 ID를 알려 준다. */
    @ExceptionHandler(RunLostException.class)
    ResponseEntity<ProblemDetail> handleRunLost(RunLostException e) {
        ProblemDetail body = OpsProblems.body(OpsErrorCode.SETTLEMENT_RUN_LOST);
        body.setProperty("runId", e.runId());
        return ResponseEntity.status(body.getStatus()).body(body);
    }

    @ExceptionHandler(AcquisitionSubmitHaltedException.class)
    ResponseEntity<ProblemDetail> handleSubmitHalted(AcquisitionSubmitHaltedException e) {
        return problem(OpsErrorCode.SETTLEMENT_PROVIDER_UNRESPONSIVE);
    }

    /** 어느 회차 때문인지 알려 준다. 두 값은 서버가 정한 것이라 요청 값이 섞이지 않는다. */
    @ExceptionHandler(SettlementCloseInProgressException.class)
    ResponseEntity<ProblemDetail> handleCloseInProgress(SettlementCloseInProgressException e) {
        ProblemDetail body = OpsProblems.body(OpsErrorCode.SETTLEMENT_CLOSE_IN_PROGRESS);
        body.setProperty("settlementRunId", e.settlementRunId());
        body.setProperty("businessDate", e.businessDate().toString());
        return ResponseEntity.status(body.getStatus()).body(body);
    }

    /** 채우지 못한 조건은 정해진 이름이라 요청 값이 섞이지 않는다. */
    @ExceptionHandler(SettlementCloseNotReadyException.class)
    ResponseEntity<ProblemDetail> handleCloseNotReady(SettlementCloseNotReadyException e) {
        ProblemDetail body = OpsProblems.body(OpsErrorCode.SETTLEMENT_CLOSE_NOT_READY);
        body.setProperty("unmet", e.unmet().stream().map(Enum::name).toList());
        return ResponseEntity.status(body.getStatus()).body(body);
    }

    @ExceptionHandler(SettlementCloseNotFoundException.class)
    ResponseEntity<ProblemDetail> handleCloseNotFound(SettlementCloseNotFoundException e) {
        return problem(OpsErrorCode.SETTLEMENT_CLOSE_NOT_FOUND);
    }

    @ExceptionHandler(SettlementCloseNotAbortableException.class)
    ResponseEntity<ProblemDetail> handleCloseNotAbortable(SettlementCloseNotAbortableException e) {
        return problem(OpsErrorCode.SETTLEMENT_CLOSE_NOT_ABORTABLE);
    }

    @ExceptionHandler(IssueNotFoundException.class)
    ResponseEntity<ProblemDetail> handleIssueNotFound(IssueNotFoundException e) {
        return problem(OpsErrorCode.ISSUE_NOT_FOUND);
    }

    @ExceptionHandler(IssueNotOpenException.class)
    ResponseEntity<ProblemDetail> handleIssueNotOpen(IssueNotOpenException e) {
        return problem(OpsErrorCode.ISSUE_NOT_OPEN);
    }

    @ExceptionHandler(AdjustmentNotFoundException.class)
    ResponseEntity<ProblemDetail> handleAdjustmentNotFound(AdjustmentNotFoundException e) {
        return problem(OpsErrorCode.ADJUSTMENT_NOT_FOUND);
    }

    @ExceptionHandler(AdjustmentRefConflictException.class)
    ResponseEntity<ProblemDetail> handleAdjustmentRefConflict(AdjustmentRefConflictException e) {
        return problem(OpsErrorCode.ADJUSTMENT_REF_CONFLICT);
    }

    @ExceptionHandler(SettlementItemNotFoundException.class)
    ResponseEntity<ProblemDetail> handleItemNotFound(SettlementItemNotFoundException e) {
        return problem(OpsErrorCode.SETTLEMENT_ITEM_NOT_FOUND);
    }

    @ExceptionHandler(SettlementSourceUnavailableException.class)
    ResponseEntity<ProblemDetail> handleSourceUnavailable(SettlementSourceUnavailableException e) {
        return problem(OpsErrorCode.SETTLEMENT_SOURCE_UNAVAILABLE);
    }

    /**
     * 거부 사유와 단계는 정해진 이름이고 파일은 ID라 요청 값이 섞이지 않는다. 남아 있던 다른 중단 파일 때문에 거부된
     * 것을 올린 파일의 거부와 가릴 수 있게 단계와 파일을 싣는다.
     */
    @ExceptionHandler(SourceFileRejectedException.class)
    ResponseEntity<ProblemDetail> handleSourceFileRejected(SourceFileRejectedException e) {
        ProblemDetail body = OpsProblems.body(OpsErrorCode.SOURCE_FILE_REJECTED);
        body.setProperty("reason", e.reason().name());
        body.setProperty("phase", e.phase().name());
        if (e.importFileId() != null) {
            body.setProperty("importFileId", e.importFileId());
        }
        return ResponseEntity.status(body.getStatus()).body(body);
    }

    @ExceptionHandler(SourceFileNotFoundException.class)
    ResponseEntity<ProblemDetail> handleSourceFileNotFound(SourceFileNotFoundException e) {
        return problem(OpsErrorCode.SOURCE_FILE_NOT_FOUND);
    }

    @ExceptionHandler(SourceFileAlreadyLoadedException.class)
    ResponseEntity<ProblemDetail> handleSourceFileAlreadyLoaded(SourceFileAlreadyLoadedException e) {
        return problem(OpsErrorCode.SOURCE_FILE_ALREADY_LOADED);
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
