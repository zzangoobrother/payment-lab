package com.paymentlab.settlement.application;

/** 이미 LOADED인 원천 파일은 다시 판정하지 않는다. */
public class SourceFileAlreadyLoadedException extends RuntimeException {

    public SourceFileAlreadyLoadedException(long importFileId) {
        super("이미 적재한 원천 파일입니다: id=" + importFileId);
    }
}
