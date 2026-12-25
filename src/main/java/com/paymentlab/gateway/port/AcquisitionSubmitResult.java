package com.paymentlab.gateway.port;

import java.time.LocalDate;

/** 매입 청구 전송 결과. */
public sealed interface AcquisitionSubmitResult {

    /** 접수. 매입 영업일의 근거는 매입 결과 파일이며 이 값은 저장하지 않는다. */
    record Accepted(LocalDate acquisitionDate) implements AcquisitionSubmitResult {
    }

    record Rejected(String rejectCode) implements AcquisitionSubmitResult {
    }

    /**
     * 결과를 확정하지 못함. 접수됐을 수도 있다.
     *
     * @param noResponse 응답을 받지 못했으면(연결 실패, timeout) true. 응답은 왔는데 해석할 수 없으면 false
     */
    record Unknown(String reason, boolean noResponse) implements AcquisitionSubmitResult {

        public Unknown(String reason) {
            this(reason, false);
        }
    }
}
