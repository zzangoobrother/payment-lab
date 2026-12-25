package com.paymentlab.ops.application;

import java.util.List;

/** 원천 파일 목록 응답. */
public record SourceFilePage(List<SourceFileView> items, int page, int size, long totalElements) {
}
