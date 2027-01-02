package com.orderlab.event;

import com.orderlab.order.Channel;
import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 결제가 보낸 이벤트(설계 5.5). {@link #parse}는 형식만 본다. 주문과 맞는지는 {@link PaymentEventRules}가 판정한다.
 * {@code cancel}은 PAYMENT_CANCELED에만 있다.
 */
record PaymentEvent(String eventId, Type type, long sequence, Instant occurredAt, long paymentId, String channel,
        String orderRef, String registrationId, long amount, Cancel cancel) {

    enum Type {
        PAYMENT_PAID,
        PAYMENT_CANCELED
    }

    record Cancel(long cancelId, long cardAmount, long pointAmount, List<String> itemRefs, long canceledTotal) {
    }

    /** 식별자는 로그에 남기므로 글자를 제한한다. */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** 빠진 필드를 0과 구분하려고 상자 타입으로 먼저 읽는다. */
    private record Body(String eventId, String type, Long sequence, String occurredAt, Long paymentId,
            String channel, String orderRef, String registrationId, Long amount, BodyCancel cancel) {
    }

    private record BodyCancel(Long cancelId, Long cardAmount, Long pointAmount, List<String> itemRefs,
            Long canceledTotal) {
    }

    /** @throws ProblemException 형식이 틀리거나 모르는 type이면 INVALID_EVENT */
    static PaymentEvent parse(byte[] json, JsonMapper jsonMapper) {
        Body body;
        try {
            body = jsonMapper.readerFor(Body.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    // 결제가 필드를 먼저 더해 배포할 수 있다. 거절하면 모든 이벤트가 격리된다
                    .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .readValue(json);
        } catch (JacksonException e) {
            // 원문 메시지에는 요청 값이 섞일 수 있어 넘기지 않는다
            throw invalid();
        }
        if (body == null || !isIdentifier(body.eventId()) || !isPositive(body.sequence())
                || !isPositive(body.paymentId()) || !isChannel(body.channel()) || !isIdentifier(body.orderRef())
                || body.registrationId() == null || body.registrationId().isBlank() || body.amount() == null) {
            throw invalid();
        }
        Type type = typeOf(body.type());
        if ((type == Type.PAYMENT_CANCELED) != (body.cancel() != null)) {
            throw invalid();
        }
        return new PaymentEvent(body.eventId(), type, body.sequence(), instantOf(body.occurredAt()),
                body.paymentId(), body.channel(), body.orderRef(), body.registrationId(), body.amount(),
                body.cancel() == null ? null : cancelOf(body.cancel()));
    }

    private static Cancel cancelOf(BodyCancel cancel) {
        if (!isPositive(cancel.cancelId()) || cancel.cardAmount() == null || cancel.pointAmount() == null
                || cancel.itemRefs() == null || cancel.itemRefs().stream().anyMatch(Objects::isNull)
                || cancel.canceledTotal() == null) {
            throw invalid();
        }
        return new Cancel(cancel.cancelId(), cancel.cardAmount(), cancel.pointAmount(),
                List.copyOf(cancel.itemRefs()), cancel.canceledTotal());
    }

    private static Type typeOf(String type) {
        for (Type candidate : Type.values()) {
            if (candidate.name().equals(type)) {
                return candidate;
            }
        }
        throw invalid();
    }

    private static Instant instantOf(String occurredAt) {
        if (occurredAt == null) {
            throw invalid();
        }
        try {
            return Instant.parse(occurredAt);
        } catch (DateTimeParseException e) {
            throw invalid();
        }
    }

    private static boolean isIdentifier(String value) {
        return value != null && IDENTIFIER.matcher(value).matches();
    }

    private static boolean isPositive(Long value) {
        return value != null && value > 0;
    }

    private static boolean isChannel(String channel) {
        for (Channel candidate : Channel.values()) {
            if (candidate.name().equals(channel)) {
                return true;
            }
        }
        return false;
    }

    private static ProblemException invalid() {
        return new ProblemException(Problems.Code.INVALID_EVENT);
    }
}
