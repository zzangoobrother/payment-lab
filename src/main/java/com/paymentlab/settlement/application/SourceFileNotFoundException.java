package com.paymentlab.settlement.application;

/** 재검증하려는 원천 파일 행이 없다. */
public class SourceFileNotFoundException extends RuntimeException {

    public SourceFileNotFoundException(long importFileId) {
        super("원천 파일이 없습니다: id=" + importFileId);
    }
}
