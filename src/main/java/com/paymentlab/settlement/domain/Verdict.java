package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;

/** 유형 하나를 평가한 결과. 평가하지 않은 유형에는 Verdict를 만들지 않는다(설계 5.7). */
public sealed interface Verdict {

    /**
     * 조건이 성립한다. 금액과 detail 등은 그때의 근거이며 없으면 null이다. 금액은 부호 있는 원 단위다.
     *
     * @param status WAITING 또는 OPEN
     */
    record Raise(IssueStatus status, Long expectedAmount, Long actualAmount, String detail, String provider,
            Long paymentId) implements Verdict {

        public Raise {
            if (status != IssueStatus.WAITING && status != IssueStatus.OPEN) {
                throw new IllegalArgumentException("이슈는 WAITING 또는 OPEN으로만 올립니다: " + status);
            }
        }

        /**
         * 금액이 {@link Money}인 호출부용. 생성자로 두면 두 금액에 null을 넘기는 호출이 모호해진다.
         */
        public static Raise ofMoney(IssueStatus status, Money expectedAmount, Money actualAmount, String detail,
                String provider, Long paymentId) {
            return new Raise(status, won(expectedAmount), won(actualAmount), detail, provider, paymentId);
        }

        private static Long won(Money amount) {
            return amount == null ? null : amount.value();
        }
    }

    /**
     * 조건이 성립하지 않는다.
     *
     * @param resolutionRef 해소 근거가 된 레코드의 참조. 근거가 레코드가 아니면 null
     */
    record Clear(String resolutionRef) implements Verdict {
    }
}
