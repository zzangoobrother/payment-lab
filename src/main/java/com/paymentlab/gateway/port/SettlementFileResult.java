package com.paymentlab.gateway.port;

/** 원천 파일 내려받기 결과. */
public sealed interface SettlementFileResult {

    record Downloaded(byte[] content) implements SettlementFileResult {
    }

    /** 크기 상한 초과. 원천 장애가 아니라 파일 거부다. */
    record TooLarge() implements SettlementFileResult {
    }

    /** 원천에서 파일을 받지 못함. */
    record Unavailable(String reason) implements SettlementFileResult {
    }
}
