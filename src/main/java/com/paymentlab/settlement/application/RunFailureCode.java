package com.paymentlab.settlement.application;

/**
 * 실패한 실행에 적는 코드(4d 설계 5.6). 운영 API의 오류 코드와 철자가 같다.
 * 사람이 보는 값이며 체인의 판정에는 쓰지 않는다.
 */
public enum RunFailureCode {
    SETTLEMENT_SOURCE_UNAVAILABLE,
    SOURCE_FILE_REJECTED,
    SETTLEMENT_PROVIDER_UNRESPONSIVE,
    SETTLEMENT_CLOSE_NOT_READY,
    INTERNAL_ERROR;

    public static RunFailureCode of(Throwable cause) {
        return switch (cause) {
            case SettlementSourceUnavailableException e -> SETTLEMENT_SOURCE_UNAVAILABLE;
            case SourceFileRejectedException e -> SOURCE_FILE_REJECTED;
            case AcquisitionSubmitHaltedException e -> SETTLEMENT_PROVIDER_UNRESPONSIVE;
            case SettlementCloseNotReadyException e -> SETTLEMENT_CLOSE_NOT_READY;
            default -> INTERNAL_ERROR;
        };
    }

    /** 실패 상세를 적는 코드는 파일에 관한 것뿐이다. */
    public boolean hasDetail() {
        return this == SETTLEMENT_SOURCE_UNAVAILABLE || this == SOURCE_FILE_REJECTED;
    }
}
