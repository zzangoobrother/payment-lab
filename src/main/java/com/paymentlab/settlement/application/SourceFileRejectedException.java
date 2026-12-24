package com.paymentlab.settlement.application;

/** 원천 파일이 검증을 통과하지 못했다. 파일 본문은 메시지에 담지 않는다. */
public class SourceFileRejectedException extends RuntimeException {

    private final RejectReason reason;

    public SourceFileRejectedException(RejectReason reason) {
        super("원천 파일을 거부했습니다: " + reason);
        this.reason = reason;
    }

    public RejectReason reason() {
        return reason;
    }
}
