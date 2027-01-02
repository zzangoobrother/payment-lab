package com.paymentlab.order;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 주문 서비스가 등록하는 주문의 내용(Phase 6c 설계 5.2). 검증을 통과한 것만 {@link #parse}가 만든다.
 * 검증은 주문 서비스와 똑같아야 한다. 주문 서비스가 받은 것을 여기서 거절하면 그 주문은 등록되지 않는다.
 * 두 서비스는 코드를 공유하지 않으므로 한쪽의 규칙을 바꾸면 다른 쪽도 바꾼다.
 */
public record OrderRegistration(String registrationId, long memberId, long amount, long couponDiscount,
        List<Item> items) {

    private static final int MAX_ITEMS = 100;
    private static final int MAX_ITEM_REF_LENGTH = 64;
    private static final Pattern UUID_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    public record Item(String itemRef, long listAmount, long productDiscount) {
    }

    /** 거절 이유. 메시지에는 이름만 담아 요청 값이 로그에 섞이지 않게 한다. */
    public static class Rejected extends RuntimeException {

        public enum Reason {
            INVALID_REQUEST,
            AMOUNT_MISMATCH,
            ORDER_CONFLICT
        }

        private final Reason reason;

        Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /** 빠진 필드를 0과 구분하려고 상자 타입으로 먼저 읽는다. */
    private record Body(String registrationId, Long memberId, Long amount, Long couponDiscount,
            List<BodyItem> items) {
    }

    private record BodyItem(String itemRef, Long listAmount, Long productDiscount) {
    }

    /**
     * @throws Rejected 형식이 틀리면 INVALID_REQUEST, 합계만 다르면 AMOUNT_MISMATCH
     */
    public static OrderRegistration parse(byte[] json, JsonMapper jsonMapper) {
        Body body;
        try {
            body = jsonMapper.readerFor(Body.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                            DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(json);
        } catch (JacksonException e) {
            // 원문 메시지에는 요청 값이 섞일 수 있어 넘기지 않는다
            throw invalid();
        }
        if (body == null
                || body.registrationId() == null || !UUID_FORMAT.matcher(body.registrationId()).matches()
                || body.memberId() == null || body.memberId() <= 0
                || body.amount() == null || body.amount() <= 0
                || body.couponDiscount() == null || body.couponDiscount() < 0
                || body.items() == null || body.items().size() > MAX_ITEMS) {
            throw invalid();
        }
        Set<String> itemRefs = new HashSet<>();
        for (BodyItem item : body.items()) {
            if (item == null || !isValidRef(item.itemRef()) || !itemRefs.add(item.itemRef())
                    || item.listAmount() == null || item.listAmount() <= 0
                    || item.productDiscount() == null || item.productDiscount() < 0
                    || item.productDiscount() > item.listAmount()) {
                throw invalid();
            }
        }
        OrderRegistration registration = new OrderRegistration(body.registrationId(), body.memberId(),
                body.amount(), body.couponDiscount(), body.items().stream()
                        .map(item -> new Item(item.itemRef(), item.listAmount(), item.productDiscount()))
                        .toList());
        registration.requireMatchingTotal();
        return registration;
    }

    /** 품목의 순서는 보지 않는다. 품목 번호는 대소문자를 구분한다. */
    boolean sameAs(OrderRegistration other) {
        // 품목 번호가 중복되지 않으므로 집합 비교로 충분하다
        return registrationId.equals(other.registrationId) && memberId == other.memberId && amount == other.amount
                && couponDiscount == other.couponDiscount && items.size() == other.items.size()
                && new HashSet<>(items).equals(new HashSet<>(other.items));
    }

    private void requireMatchingTotal() {
        if (items.isEmpty()) {
            if (couponDiscount != 0) {
                throw mismatch();
            }
            return;
        }
        long discounted = 0;
        try {
            for (Item item : items) {
                discounted = Math.addExact(discounted, item.listAmount() - item.productDiscount());
            }
        } catch (ArithmeticException e) {
            throw mismatch();
        }
        // 두 값 모두 0 이상이라 뺄셈은 넘치지 않는다
        if (discounted - couponDiscount != amount) {
            throw mismatch();
        }
    }

    /** 길이는 VARCHAR(64)와 같이 문자 수로 센다. 짝 없는 서로게이트는 저장하면 "?"로 바뀌므로 거절한다. */
    private static boolean isValidRef(String itemRef) {
        return itemRef != null && !itemRef.isBlank()
                && itemRef.codePointCount(0, itemRef.length()) <= MAX_ITEM_REF_LENGTH
                && itemRef.codePoints().noneMatch(codePoint ->
                        codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE);
    }

    private static Rejected invalid() {
        return new Rejected(Rejected.Reason.INVALID_REQUEST);
    }

    private static Rejected mismatch() {
        return new Rejected(Rejected.Reason.AMOUNT_MISMATCH);
    }
}
