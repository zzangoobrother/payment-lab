package com.paymentlab.gateway.port;

import java.time.LocalDate;

/**
 * 정산이 쓰는 결제사 포트. 승인용 회로·Bulkhead를 거치지 않고 회로 집계에도 넣지 않는다(설계 5.6).
 * POST를 자동으로 다시 보내지 않는다.
 */
public interface SettlementGateway {

    /** 매입 청구를 보낸다. 결과를 확정하지 못하면 Unknown이며, 호출자가 같은 requestId로 다시 보내 확정한다. */
    AcquisitionSubmitResult submit(AcquisitionSubmission submission);

    /**
     * 영업일의 원천 파일을 내려받는다.
     *
     * @param fileType transactions 또는 acquisitions
     * @param maxBytes 파일 크기 상한. 넘으면 TooLarge
     */
    SettlementFileResult download(String provider, String fileType, LocalDate businessDate, long maxBytes);
}
