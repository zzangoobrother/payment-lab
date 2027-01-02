package com.paymentlab.outbox.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.shared.money.Money;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 서비스에 보내는 이벤트 본문(설계 5.5). 필드 이름과 순서는 두 앱의 계약이므로 전역 JSON 설정을 따르지 않는다.
 */
public final class PaymentEventPayload {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @JsonPropertyOrder({"eventId", "type", "sequence", "occurredAt", "paymentId", "channel", "orderRef",
            "registrationId", "amount", "cancel"})
    private record Event(String eventId, String type, int sequence, String occurredAt, long paymentId,
            String channel, String orderRef, String registrationId, long amount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Cancel cancel) {
    }

    @JsonPropertyOrder({"cancelId", "cardAmount", "pointAmount", "itemRefs", "canceledTotal"})
    private record Cancel(long cancelId, long cardAmount, long pointAmount, List<String> itemRefs,
            long canceledTotal) {
    }

    private PaymentEventPayload() {
    }

    /** 결제 완료는 그 결제의 첫 이벤트라서 순번이 1이다. */
    public static String paid(String eventId, Payment payment, Instant now) {
        return write(eventId, "PAYMENT_PAID", 1, payment, null, now);
    }

    public static String canceled(String eventId, int sequence, Payment payment, PaymentCancel cancel,
            Money canceledTotal, List<String> itemRefs, Instant now) {
        return write(eventId, "PAYMENT_CANCELED", sequence, payment,
                new Cancel(cancel.id(), cancel.cardAmount().value(), cancel.pointAmount().value(), itemRefs,
                        canceledTotal.value()),
                now);
    }

    private static String write(String eventId, String type, int sequence, Payment payment, Cancel cancel,
            Instant now) {
        return JSON.writeValueAsString(new Event(eventId, type, sequence,
                now.truncatedTo(ChronoUnit.MICROS).toString(), payment.id(), payment.channel().name(),
                payment.orderRef(), payment.orderRegistrationId(), payment.amount().value(), cancel));
    }
}
