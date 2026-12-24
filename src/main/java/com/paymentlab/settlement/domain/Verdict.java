package com.paymentlab.settlement.domain;

import com.paymentlab.shared.money.Money;

/** 유형 하나를 평가한 결과. 평가하지 않은 유형에는 Verdict를 만들지 않는다(설계 5.7). */
public sealed interface Verdict {

    /**
     * 조건이 성립한다. 금액과 detail 등은 그때의 근거이며 없으면 null이다.
     *
     * @param status WAITING 또는 OPEN
     */
    record Raise(IssueStatus status, Money expectedAmount, Money actualAmount, String detail, String provider,
            Long paymentId) implements Verdict {

        public Raise {
            if (status != IssueStatus.WAITING && status != IssueStatus.OPEN) {
                throw new IllegalArgumentException("이슈는 WAITING 또는 OPEN으로만 올립니다: " + status);
            }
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
