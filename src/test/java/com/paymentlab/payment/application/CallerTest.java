package com.paymentlab.payment.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.paymentlab.shared.Channel;
import org.junit.jupiter.api.Test;

/** 호출자 종류별 소유권 판정, 멱등성 범위, 생성 검증. */
class CallerTest {

    @Test
    void memberHandlesOnlyOwnOnlineTransactions() {
        Caller member = new Caller.Member(1);

        assertThat(member.owns(Channel.ONLINE, 1)).isTrue();
        assertThat(member.owns(Channel.ONLINE, 2)).isFalse();
        assertThat(member.owns(Channel.POS, 1)).isFalse();
        assertThat(member.handles(Channel.ONLINE)).isTrue();
        assertThat(member.handles(Channel.POS)).isFalse();
        assertThat(member.logLabel()).isEqualTo("MEMBER:1");
        assertThat(new Caller.Member(Long.MAX_VALUE).idempotencyScope()).isEqualTo("ONLINE:9223372036854775807")
                .hasSizeLessThanOrEqualTo(32);
    }

    @Test
    void terminalHandlesEveryPosTransaction() {
        Caller terminal = new Caller.Terminal("T-01");

        assertThat(terminal.owns(Channel.POS, 1)).isTrue();
        assertThat(terminal.owns(Channel.ONLINE, 1)).isFalse();
        assertThat(terminal.handles(Channel.POS)).isTrue();
        assertThat(terminal.handles(Channel.ONLINE)).isFalse();
        assertThat(terminal.logLabel()).isEqualTo("TERMINAL:T-01");
        assertThat(terminal.idempotencyScope()).isEqualTo("POS");
    }

    @Test
    void channelFollowsCallerKind() {
        assertThat(new Caller.Member(1).channel()).isEqualTo(Channel.ONLINE);
        assertThat(new Caller.Terminal("T-01").channel()).isEqualTo(Channel.POS);
    }

    @Test
    void invalidIdentityIsRejected() {
        for (long memberId : new long[] {0, -1}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new Caller.Member(memberId));
        }
        for (String terminalId : new String[] {null, "", "T 01", "T".repeat(65)}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new Caller.Terminal(terminalId));
        }
        assertThat(new Caller.Terminal("T".repeat(64)).terminalId()).hasSize(64);
    }
}
