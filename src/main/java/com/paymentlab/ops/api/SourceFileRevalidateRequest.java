package com.paymentlab.ops.api;

/** 원천 파일 재검증 요청 본문. 검증은 서비스가 한다. */
public record SourceFileRevalidateRequest(String reason) {
}
