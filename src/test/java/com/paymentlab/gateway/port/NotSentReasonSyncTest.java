package com.paymentlab.gateway.port;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** PaymentCompletion.toDomain이 이름으로 변환하므로 포트의 모든 값이 도메인에 있어야 한다. */
class NotSentReasonSyncTest {

    @Test
    void everyPortReasonExistsInDomain() {
        Set<String> port = names(NotSentReason.values());
        Set<String> domain = names(com.paymentlab.payment.domain.NotSentReason.values());
        assertThat(domain).containsAll(port);
        // 도메인에만 있는 값은 복구 조회로 확정되는 사유뿐이다(포트에서 나오지 않는다)
        Set<String> domainOnly = new java.util.HashSet<>(domain);
        domainOnly.removeAll(port);
        assertThat(domainOnly).containsExactly("CONFIRMED_NOT_PROCESSED");
    }

    private static Set<String> names(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).collect(Collectors.toSet());
    }
}
