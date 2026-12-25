package com.paymentlab.ops.api;

import com.paymentlab.ops.application.FeePolicyView;
import java.util.List;

/** 수수료 정책 버전 등록 요청 본문. 검증은 서비스가 한다. */
public record FeePolicyRequest(String version, String effectiveFrom, List<FeePolicyView.Rate> rates, String reason) {
}
