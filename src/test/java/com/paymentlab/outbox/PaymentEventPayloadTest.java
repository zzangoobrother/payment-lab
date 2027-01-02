package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.outbox.application.PaymentEventPayload;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.Payment;
import com.paymentlab.payment.domain.PaymentCancel;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 이벤트 본문(Phase 6c 설계 5.5). */
class PaymentEventPayloadTest {

    private static final Instant NOW = Instant.parse("2027-01-01T09:00:00.123456789Z");
    private static final String REGISTRATION_ID = "0f8fad5b-d9cb-469f-a165-70867728950e";

    private static Payment payment() {
        Payment payment = Payment.start("O-1", Channel.ONLINE, 1L, Money.won(85_000),
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(85_000))), "DEFAULT", REGISTRATION_ID, NOW);
        ReflectionTestUtils.setField(payment, "id", 10L);
        return payment;
    }

    private static PaymentCancel cancel() {
        PaymentCancel cancel = PaymentCancel.start(10L, Money.won(26_000), Money.won(8_000), 7L, NOW);
        ReflectionTestUtils.setField(cancel, "id", 3L);
        return cancel;
    }

    @Test
    void canceledMatchesTheDesignExample() {
        String payload = PaymentEventPayload.canceled("E-2", 2, payment(), cancel(), Money.won(34_000),
                List.of("B"), NOW);

        assertThat(payload).isEqualTo("{\"eventId\":\"E-2\",\"type\":\"PAYMENT_CANCELED\",\"sequence\":2,"
                + "\"occurredAt\":\"2027-01-01T09:00:00.123456Z\",\"paymentId\":10,\"channel\":\"ONLINE\","
                + "\"orderRef\":\"O-1\",\"registrationId\":\"" + REGISTRATION_ID + "\",\"amount\":85000,"
                + "\"cancel\":{\"cancelId\":3,\"cardAmount\":26000,\"pointAmount\":8000,\"itemRefs\":[\"B\"],"
                + "\"canceledTotal\":34000}}");
    }

    @Test
    void paidHasNoCancel() {
        String payload = PaymentEventPayload.paid("E-1", payment(), NOW);

        assertThat(payload).isEqualTo("{\"eventId\":\"E-1\",\"type\":\"PAYMENT_PAID\",\"sequence\":1,"
                + "\"occurredAt\":\"2027-01-01T09:00:00.123456Z\",\"paymentId\":10,\"channel\":\"ONLINE\","
                + "\"orderRef\":\"O-1\",\"registrationId\":\"" + REGISTRATION_ID + "\",\"amount\":85000}");
    }

    @Test
    void itemRefsSurviveUtf8RoundTrip() {
        List<String> itemRefs = List.of("가\"😀", "a", "A");

        String payload = PaymentEventPayload.canceled("E-2", 2, payment(), cancel(), Money.won(34_000), itemRefs,
                NOW);
        JsonNode body = JsonMapper.builder().build().readTree(payload.getBytes(StandardCharsets.UTF_8));

        assertThat(body.path("cancel").path("itemRefs").valueStream().map(JsonNode::asString))
                .containsExactlyElementsOf(itemRefs);
    }
}
