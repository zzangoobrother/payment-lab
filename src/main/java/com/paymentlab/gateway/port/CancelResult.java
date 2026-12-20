package com.paymentlab.gateway.port;

import com.paymentlab.shared.money.Money;

/**
 * 취소 요청의 결과. 확정(Canceled, Rejected)이 아니면 모두 Unknown이다.
 */
public sealed interface CancelResult {

    /** 결제사가 취소를 확정했다. */
    record Canceled(String cancelExtTxId, Money amount) implements CancelResult {}

    /** 결제사가 취소를 거절했다. */
    record Rejected(String rejectCode, Money amount) implements CancelResult {}

    /** 결과를 확정할 수 없다. 사유 코드는 decisions.md 사유 표를 따른다. */
    record Unknown(String reason) implements CancelResult {}
}
