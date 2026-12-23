package com.paymentlab.point.application;

/** 예약 해제 결과. Skipped면 어떤 행도 바뀌지 않았다. */
public sealed interface ReleaseResult {

    record Released() implements ReleaseResult {
    }

    record Skipped(ReleaseBlock reason) implements ReleaseResult {
    }
}
