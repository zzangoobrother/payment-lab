package com.paymentlab.ops.application;

import java.util.List;

/** 복구 작업 목록 응답. */
public record RecoveryTaskPage(List<RecoveryTaskView> items, int page, int size, long totalElements) {
}
