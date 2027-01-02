package com.orderlab.event;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 이벤트를 주문에 반영할지 판정한다(설계 5.7의 3, 5~7). DB를 모른다.
 * 같은 이벤트를 이미 받았는지(4)는 수신 기록을 아는 호출자가 이 판정보다 먼저 본다.
 */
final class PaymentEventRules {

    /** 잠근 주문의 지금 상태. */
    record OrderState(String registrationId, long amount, String status, Long paymentId, long canceledAmount,
            long lastSequence, List<Item> items) {

        record Item(String itemRef, boolean canceled) {
        }
    }

    sealed interface Decision {

        /** 반영한다. {@code itemRefs}는 이번에 취소로 표시할 품목이다. */
        record Apply(String newStatus, long canceledAmount, List<String> itemRefs) implements Decision {
        }

        /** 앞 순번이 아직 오지 않았다 */
        record Gap() implements Decision {
        }

        record Reject(Reason reason) implements Decision {
        }
    }

    /** 거절한 까닭. 로그에 남기므로 값을 담지 않는다. */
    enum Reason {
        REGISTRATION,
        SEQUENCE,
        AMOUNT,
        STATUS,
        PAYMENT_ID,
        CANCEL_AMOUNT,
        ITEMS
    }

    private PaymentEventRules() {
    }

    static boolean sameRegistration(OrderState order, PaymentEvent event) {
        return order.registrationId().equals(event.registrationId());
    }

    static Decision decide(OrderState order, PaymentEvent event) {
        if (!sameRegistration(order, event)) {
            return reject(Reason.REGISTRATION);
        }
        if (event.sequence() > order.lastSequence() + 1) {
            return new Decision.Gap();
        }
        if (event.sequence() <= order.lastSequence()) {
            return reject(Reason.SEQUENCE);
        }
        if (event.amount() != order.amount()) {
            return reject(Reason.AMOUNT);
        }
        return switch (event.type()) {
            case PAYMENT_PAID -> "PAYMENT_PENDING".equals(order.status())
                    ? new Decision.Apply("PAID", 0, List.of())
                    : reject(Reason.STATUS);
            case PAYMENT_CANCELED -> decideCancel(order, event);
        };
    }

    private static Decision decideCancel(OrderState order, PaymentEvent event) {
        if (!"PAID".equals(order.status()) && !"PARTIALLY_CANCELED".equals(order.status())) {
            return reject(Reason.STATUS);
        }
        if (order.paymentId() != event.paymentId()) {
            return reject(Reason.PAYMENT_ID);
        }
        PaymentEvent.Cancel cancel = event.cancel();
        long card = cancel.cardAmount();
        long point = cancel.pointAmount();
        long remaining = order.amount() - order.canceledAmount();
        // 합이 넘치지 않도록 남은 금액에서 빼며 비교한다
        if (card < 0 || point < 0 || card > remaining || point > remaining - card || card + point == 0) {
            return reject(Reason.CANCEL_AMOUNT);
        }
        long total = order.canceledAmount() + card + point;
        if (cancel.canceledTotal() != total) {
            return reject(Reason.CANCEL_AMOUNT);
        }
        boolean full = total == order.amount();
        List<String> itemRefs = cancel.itemRefs();
        Set<String> open = order.items().stream()
                .filter(item -> !item.canceled())
                .map(OrderState.Item::itemRef)
                .collect(Collectors.toSet());
        Set<String> canceling = new HashSet<>(itemRefs);
        if (canceling.size() != itemRefs.size() || !open.containsAll(canceling)) {
            return reject(Reason.ITEMS);
        }
        if (order.items().isEmpty()) {
            // 품목이 없는 결제는 부분 취소를 하지 않는다
            if (!full) {
                return reject(Reason.ITEMS);
            }
        } else if (canceling.isEmpty() || (canceling.size() == open.size()) != full) {
            return reject(Reason.ITEMS);
        }
        return new Decision.Apply(full ? "CANCELED" : "PARTIALLY_CANCELED", total, itemRefs);
    }

    private static Decision reject(Reason reason) {
        return new Decision.Reject(reason);
    }
}
