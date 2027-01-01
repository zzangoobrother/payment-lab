package com.orderlab.order;

import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** 주문의 내용(설계 5.2). 검증을 통과한 것만 {@link #parse}가 만든다. 품목은 받은 순서를 지킨다. */
public record OrderContent(long memberId, long amount, long couponDiscount, List<Item> items) {

    private static final int MAX_ITEMS = 100;
    private static final int MAX_ITEM_REF_LENGTH = 64;

    public record Item(String itemRef, long listAmount, long productDiscount) {
    }

    /** 빠진 필드를 0과 구분하려고 상자 타입으로 먼저 읽는다. */
    private record Body(Long memberId, Long amount, Long couponDiscount, List<BodyItem> items) {
    }

    private record BodyItem(String itemRef, Long listAmount, Long productDiscount) {
    }

    /**
     * @throws ProblemException 형식이 틀리면 INVALID_REQUEST, 합계만 다르면 AMOUNT_MISMATCH
     */
    public static OrderContent parse(byte[] json, JsonMapper jsonMapper) {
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
        if (body == null || body.memberId() == null || body.memberId() <= 0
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
        OrderContent content = new OrderContent(body.memberId(), body.amount(), body.couponDiscount(),
                body.items().stream()
                        .map(item -> new Item(item.itemRef(), item.listAmount(), item.productDiscount()))
                        .toList());
        content.requireMatchingTotal();
        return content;
    }

    /** 품목의 순서는 보지 않는다. 품목 번호는 대소문자를 구분한다. */
    public boolean sameAs(OrderContent other) {
        // 품목 번호가 중복되지 않으므로 집합 비교로 충분하다
        return memberId == other.memberId && amount == other.amount && couponDiscount == other.couponDiscount
                && items.size() == other.items.size() && new HashSet<>(items).equals(new HashSet<>(other.items));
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

    private static ProblemException invalid() {
        return new ProblemException(Problems.Code.INVALID_REQUEST);
    }

    private static ProblemException mismatch() {
        return new ProblemException(Problems.Code.AMOUNT_MISMATCH);
    }
}
