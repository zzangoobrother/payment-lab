package com.paymentlab.ops.application;

import com.paymentlab.settlement.application.PayoutGroupDetail;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 지급 그룹 하나의 근거(설계 5.9). 값은 조회 시점에 대사와 같은 코드로 계산하므로 대사가 본 값과 다를 수 있어
 * 이슈의 최종 확인 시각을 함께 준다. 금액은 원 단위이며 구할 수 없으면 null이다.
 *
 * @param payout     지급 예정. 없으면 null
 * @param finalLoaded 매입 영업일들 모두에 최종본 매입 결과가 적재됐는지
 * @param feeRate    그 결제사의 요율. 없으면 null
 * @param members    그 그룹을 가리키는 ACQUIRED 결과마다 하나
 * @param close      그 그룹이 확정된 회차. 마감되지 않았으면 null
 */
public record PayoutGroupView(String provider, String payoutGroupId, Payout payout, Set<LocalDate> acquisitionDates,
        boolean finalLoaded, Long ourNet, String policyVersion, BigDecimal feeRate, Long ourFee, Long payoutGross,
        Long expectedDeposit, Long depositSum, List<Issue> issues, List<PayoutGroupDetail.Member> members,
        List<Deposit> deposits, Close close) {

    /** 결제사가 보낸 지급 예정. */
    public record Payout(String status, long netAmount, long feeAmount, LocalDate expectedDate, String merchantId,
            String currency) {
    }

    /** 그 그룹의 이슈. difference는 actualAmount − expectedAmount다. */
    public record Issue(String issueType, String status, Long expectedAmount, Long actualAmount, Long difference,
            Instant lastSeenAt) {
    }

    /** 그 그룹의 항목이 들어간 확정 회차. */
    public record Close(long settlementRunId, LocalDate businessDate, int revision) {
    }

    /** 그 그룹을 가리키는 은행 입금. */
    public record Deposit(String bankTransactionId, LocalDate actualDate, long amount) {
    }
}
