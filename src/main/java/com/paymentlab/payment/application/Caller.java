package com.paymentlab.payment.application;

import com.paymentlab.shared.Channel;
import java.util.regex.Pattern;

/** 결제 API의 호출자. 어떤 거래를 다룰 수 있는지는 여기 한 곳에서만 판정한다. */
public sealed interface Caller {

    /** 이 채널의 거래를 다룰 수 있는 호출자인지. 대상을 조회하기 전에 쓴다. */
    boolean handles(Channel channel);

    /** 이 채널과 회원의 거래를 다룰 수 있는지. */
    boolean owns(Channel channel, long memberId);

    /** 호출자가 속한 채널. */
    Channel channel();

    /** 멱등성 키를 구분하는 범위. */
    String idempotencyScope();

    /** 로그용. "MEMBER:1", "TERMINAL:T-01" */
    String logLabel();

    /** 온라인 회원. 자기 온라인 거래만 다룬다. */
    record Member(long memberId) implements Caller {

        public Member {
            if (memberId <= 0) {
                throw new IllegalArgumentException("회원 ID는 양수여야 합니다");
            }
        }

        @Override
        public boolean handles(Channel channel) {
            return channel == Channel.ONLINE;
        }

        @Override
        public boolean owns(Channel channel, long memberId) {
            return handles(channel) && this.memberId == memberId;
        }

        @Override
        public Channel channel() {
            return Channel.ONLINE;
        }

        @Override
        public String idempotencyScope() {
            return "ONLINE:" + memberId;
        }

        @Override
        public String logLabel() {
            return "MEMBER:" + memberId;
        }
    }

    /** 매장 단말. POS 거래 전부를 다룬다. */
    record Terminal(String terminalId) implements Caller {

        private static final Pattern TERMINAL_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

        public Terminal {
            if (terminalId == null || !TERMINAL_ID.matcher(terminalId).matches()) {
                throw new IllegalArgumentException("단말 ID 형식이 올바르지 않습니다");
            }
        }

        @Override
        public boolean handles(Channel channel) {
            return channel == Channel.POS;
        }

        @Override
        public boolean owns(Channel channel, long memberId) {
            return handles(channel);
        }

        @Override
        public Channel channel() {
            return Channel.POS;
        }

        @Override
        public String idempotencyScope() {
            return "POS";
        }

        @Override
        public String logLabel() {
            return "TERMINAL:" + terminalId;
        }
    }
}
