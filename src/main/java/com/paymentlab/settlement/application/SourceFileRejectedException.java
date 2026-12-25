package com.paymentlab.settlement.application;

import java.time.LocalDate;

/** 원천 파일이 검증을 통과하지 못했다. 파일 본문은 메시지에 담지 않는다. */
public class SourceFileRejectedException extends RuntimeException {

    private final RejectReason reason;
    private final Long importFileId;
    private final LocalDate businessDate;
    private final FailureNote.Phase phase;

    /** 가리킬 파일 행이 없는 거부. */
    public SourceFileRejectedException(RejectReason reason) {
        this(reason, null, null, FailureNote.Phase.LOAD);
    }

    public SourceFileRejectedException(RejectReason reason, Long importFileId, LocalDate businessDate,
            FailureNote.Phase phase) {
        super("원천 파일을 거부했습니다: " + reason);
        this.reason = reason;
        this.importFileId = importFileId;
        this.businessDate = businessDate;
        this.phase = phase;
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
}
