package com.paymentlab.settlement.application;

import com.paymentlab.settlement.domain.ImportFileStatus;
import java.time.LocalDate;

/** 원천 파일이 검증을 통과하지 못했다. 파일 본문은 메시지에 담지 않는다. */
public class SourceFileRejectedException extends RuntimeException {

    private final RejectReason reason;
    private final Long importFileId;
    private final LocalDate businessDate;
    private final FailureNote.Phase phase;
    private final ImportFileStatus statusBefore;
    private final ImportFileStatus statusAfter;

    /** 가리킬 파일 행이 없는 거부. */
    public SourceFileRejectedException(RejectReason reason) {
        this(reason, null, null, FailureNote.Phase.LOAD);
    }

    public SourceFileRejectedException(RejectReason reason, Long importFileId, LocalDate businessDate,
            FailureNote.Phase phase) {
        this(reason, importFileId, businessDate, phase, null, null);
    }

    private SourceFileRejectedException(RejectReason reason, Long importFileId, LocalDate businessDate,
            FailureNote.Phase phase, ImportFileStatus statusBefore, ImportFileStatus statusAfter) {
        super("원천 파일을 거부했습니다: " + reason);
        this.reason = reason;
        this.importFileId = importFileId;
        this.businessDate = businessDate;
        this.phase = phase;
        this.statusBefore = statusBefore;
        this.statusAfter = statusAfter;
    }

    /** 재검증이 대상 파일을 다시 판정해 거부했다. 그 실행이 본 상태와 만든 상태를 싣는다. */
    static SourceFileRejectedException onRevalidation(RejectReason reason, long importFileId, LocalDate businessDate,
            ImportFileStatus statusBefore, ImportFileStatus statusAfter) {
        return new SourceFileRejectedException(reason, importFileId, businessDate, FailureNote.Phase.REVALIDATION,
                statusBefore, statusAfter);
    }

    public RejectReason reason() {
        return reason;
    }

    /** 거부된 파일 행의 ID. 파일 행이 없으면 null. */
    public Long importFileId() {
        return importFileId;
    }

    /** 그 파일 행의 영업일. 작업의 영업일과 다를 수 있다. 파일 행이 없으면 null. */
    public LocalDate businessDate() {
        return businessDate;
    }

    public FailureNote.Phase phase() {
        return phase;
    }

    /** 재검증이 대상 파일을 거부했을 때의 전 상태. 그 밖의 거부(선완료 포함)는 null. */
    public ImportFileStatus statusBefore() {
        return statusBefore;
    }

    /** 재검증이 대상 파일을 거부했을 때의 뒤 상태. 그 밖의 거부(선완료 포함)는 null. */
    public ImportFileStatus statusAfter() {
        return statusAfter;
    }
}
