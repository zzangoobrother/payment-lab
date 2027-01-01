package com.paymentlab.payment.domain;

import com.paymentlab.shared.money.Money;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 잠근 뒤의 취소 판정(설계 5.3). DB를 알지 못하며 Payment 잠금 아래에서 읽은 값만 받는다.
 * 확정본이 없는 결제는 lines가 비고, 대상은 품목 대신 결제 전체다.
 */
public final class CancelPlanner {

    private CancelPlanner() {
    }

    /** 확정본 품목 한 줄의 카드 몫과 포인트 몫. */
    public record LineState(long lineId, String itemRef, Money cardAmount, Money pointAmount) {

        private boolean isFree() {
            return !cardAmount.isPositive() && !pointAmount.isPositive();
        }
    }

    /** 진행 중이거나 완료된 취소 건과 그 품목. 거절·미처리로 닫힌 건은 넘기지 않는다. */
    public record CancelState(long cancelId, CancelStatus status, Set<Long> lineIds) {
    }

    public sealed interface CancelPlan {

        /**
         * 새 취소를 시작한다. 확정본이 없으면 금액을 정할 수 없어 0이고 lineIds가 비며, 호출자가 Leg 금액으로 채운다.
         */
        record Start(Money cardAmount, Money pointAmount, List<Long> lineIds) implements CancelPlan {
        }

        /** 같은 대상의 취소가 이미 있다. 그 결과로 응답한다. */
        record Observe(long cancelId) implements CancelPlan {
        }

        /** 남은 것 전부를 요청했는데 결제가 이미 전액 취소됐다. */
        record AlreadyCanceled() implements CancelPlan {
        }

        record Refuse(PaymentErrorCode code) implements CancelPlan {
        }
    }

    /**
     * @param lines 확정본의 품목 전부
     * @param itemRefs 대상 품목. null이면 완료된 취소에 들지 않은 품목 전부다
     */
    public static CancelPlan plan(PaymentStatus status, List<LineState> lines, List<CancelState> cancels,
            List<String> itemRefs) {
        if (status != PaymentStatus.PAID && status != PaymentStatus.CANCELING && status != PaymentStatus.CANCELED) {
            return refuse(PaymentErrorCode.PAYMENT_NOT_CANCELABLE);
        }
        if (itemRefs == null && status == PaymentStatus.CANCELED) {
            return new CancelPlan.AlreadyCanceled();
        }
        if (lines.isEmpty()) {
            return itemRefs != null ? refuse(PaymentErrorCode.PARTIAL_CANCEL_NOT_SUPPORTED)
                    : planWholePayment(status, cancels);
        }
        Set<Long> completed = cancels.stream()
                .filter(cancel -> cancel.status() == CancelStatus.COMPLETED)
                .flatMap(cancel -> cancel.lineIds().stream())
                .collect(Collectors.toSet());
        Set<String> requested = itemRefs == null ? null : Set.copyOf(itemRefs);
        if (requested != null && !lines.stream().map(LineState::itemRef).collect(Collectors.toSet())
                .containsAll(requested)) {
            return refuse(PaymentErrorCode.UNKNOWN_ITEM);
        }
        List<LineState> target = lines.stream()
                .filter(line -> requested == null ? !completed.contains(line.lineId())
                        : requested.contains(line.itemRef()))
                .toList();
        if (target.stream().allMatch(LineState::isFree)) {
            return refuse(PaymentErrorCode.NOTHING_TO_CANCEL);
        }
        // 0원 품목은 마지막 취소에 딸려 가므로 양쪽에서 빼고 비교한다
        Set<Long> freeIds = lines.stream().filter(LineState::isFree).map(LineState::lineId)
                .collect(Collectors.toSet());
        Set<Long> targetIds = target.stream().map(LineState::lineId).collect(Collectors.toSet());
        Set<Long> targetPaid = without(targetIds, freeIds);
        for (CancelState cancel : cancels) {
            if (without(cancel.lineIds(), freeIds).equals(targetPaid)) {
                return new CancelPlan.Observe(cancel.cancelId());
            }
        }
        // CANCELING이면 진행 중인 취소 건이 있어야 한다. 없더라도 새 취소를 만들지 않는다
        if (status == PaymentStatus.CANCELING
                || cancels.stream().anyMatch(cancel -> cancel.status() == CancelStatus.IN_PROGRESS)) {
            return refuse(PaymentErrorCode.CANCEL_IN_PROGRESS);
        }
        if (target.stream().anyMatch(line -> completed.contains(line.lineId()))) {
            return refuse(PaymentErrorCode.ITEM_ALREADY_CANCELED);
        }
        if (status != PaymentStatus.PAID) {
            return refuse(PaymentErrorCode.PAYMENT_NOT_CANCELABLE);
        }
        // 이번 취소로 낼 금액이 있는 품목이 남지 않으면 남은 0원 품목도 함께 넣는다
        boolean last = lines.stream()
                .filter(line -> !line.isFree())
                .allMatch(line -> completed.contains(line.lineId()) || targetIds.contains(line.lineId()));
        List<Long> lineIds = lines.stream()
                .filter(line -> targetIds.contains(line.lineId())
                        || (last && line.isFree() && !completed.contains(line.lineId())))
                .map(LineState::lineId)
                .toList();
        return new CancelPlan.Start(Money.sum(target.stream().map(LineState::cardAmount).toList()),
                Money.sum(target.stream().map(LineState::pointAmount).toList()), lineIds);
    }

    /** 확정본이 없는 결제의 전체 취소. */
    private static CancelPlan planWholePayment(PaymentStatus status, List<CancelState> cancels) {
        for (CancelState cancel : cancels) {
            if (cancel.status() == CancelStatus.IN_PROGRESS) {
                return new CancelPlan.Observe(cancel.cancelId());
            }
        }
        // CANCELING에는 진행 중인 취소 건이 있어야 한다. 없으면 새 취소를 만들지 않는다
        return status == PaymentStatus.PAID ? new CancelPlan.Start(Money.ZERO, Money.ZERO, List.of())
                : refuse(PaymentErrorCode.CANCEL_IN_PROGRESS);
    }

    private static Set<Long> without(Set<Long> ids, Set<Long> excluded) {
        Set<Long> result = new HashSet<>(ids);
        result.removeAll(excluded);
        return result;
    }

    private static CancelPlan refuse(PaymentErrorCode code) {
        return new CancelPlan.Refuse(code);
    }
}
