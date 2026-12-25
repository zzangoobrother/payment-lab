package com.paymentlab.settlement.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class PayoutRefTest {

    @Test
    void roundTripsColonAndPercent() {
        assertThat(PayoutRef.of("A", "G-1")).isEqualTo("A:G-1");
        assertThat(PayoutRef.of("A:B", "G%3A:1")).isEqualTo("A%3AB:G%253A%3A1");
        for (String id : new String[] {"G-1", ":", "%", "%25", "%3A", "a:b%c"}) {
            assertThat(PayoutRef.parse(PayoutRef.of("A", id))).contains(new PayoutRef.Key("A", id));
        }
    }

    @Test
    void payoutRefParseRejectsMalformedWithoutThrowing() {
        for (String ref : new String[] {"", ":", "A", "A:", ":G", "A:B:C", "A:%ZZ", "A:%", "A:%2", "A:%3a",
                "A:100%", "%41:G", "A:%%253A"}) {
            assertThat(PayoutRef.parse(ref)).as(ref).isEqualTo(Optional.empty());
        }
        assertThat(PayoutRef.parse(null)).isEmpty();
        // 긴 입력에서도 스택을 다 쓰지 않는다
        String longId = "g".repeat(100_000);
        assertThat(PayoutRef.parse("A:" + longId)).contains(new PayoutRef.Key("A", longId));
    }
}
