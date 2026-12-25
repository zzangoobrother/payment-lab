package com.paymentlab.ops.application;

import java.util.List;

/** 일별 체인의 영업일 행 목록 응답. */
public record ScheduleDayPage(List<ScheduleDayView> items, int page, int size, long totalElements) {
}
