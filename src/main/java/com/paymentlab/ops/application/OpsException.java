package com.paymentlab.ops.application;

/** 운영 API가 코드로 구분해 응답하는 오류. 메시지에는 요청 값을 담지 않는다. */
public class OpsException extends RuntimeException {

    private final OpsErrorCode code;

    public OpsException(OpsErrorCode code) {
        super(code.name());
        this.code = code;
    }

    public OpsErrorCode code() {
        return code;
    }
}
