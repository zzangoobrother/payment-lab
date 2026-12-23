package com.paymentlab.settlement.domain;

/** 원천 파일 적재 상태(설계 5.5). LOADED인 파일의 레코드만 대사에 보인다. */
public enum ImportFileStatus {
    LOADING,
    LOADED,
    REJECTED
}
