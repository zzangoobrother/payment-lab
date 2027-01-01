package com.paymentlab.payment.application;

import com.paymentlab.payment.domain.PaymentQuoteLine;
import com.paymentlab.shared.money.Money;
import java.util.List;
import java.util.Set;

/** 결제 조회용 확정본 품목 한 줄. canceled는 이 품목의 취소가 완료됐는지다(진행 중은 false). */
public record ItemView(String itemRef, Money cardAmount, Money pointAmount, boolean canceled) {

    static List<ItemView> listOf(List<PaymentQuoteLine> lines, Set<Long> canceledLineIds) {
        return lines.stream()
                .map(line -> new ItemView(line.itemRef(), line.cardAmount(), line.pointAmount(),
                        canceledLineIds.contains(line.id())))
                .toList();
    }
}
