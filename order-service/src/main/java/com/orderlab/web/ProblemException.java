package com.orderlab.web;

/** 오류 코드로 응답을 정하는 예외. 메시지에는 코드 이름만 담는다. */
public class ProblemException extends RuntimeException {

    private final Problems.Code code;

    public ProblemException(Problems.Code code) {
        super(code.name());
        this.code = code;
    }

    public Problems.Code code() {
        return code;
    }
}
