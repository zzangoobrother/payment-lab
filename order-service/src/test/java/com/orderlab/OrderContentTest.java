package com.orderlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.orderlab.order.OrderContent;
import com.orderlab.support.OrderIntegrationTest;
import com.orderlab.web.ProblemException;
import com.orderlab.web.Problems;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 설계 5.2의 본문 검증. 운영과 같은 JsonMapper 설정으로 확인한다. */
class OrderContentTest extends OrderIntegrationTest {

    private static final long MAX = Long.MAX_VALUE;

    private OrderContent parse(String body) {
        return OrderContent.parse(body.getBytes(StandardCharsets.UTF_8), jsonMapper);
    }

    private Problems.Code rejection(String body) {
        return catchThrowableOfType(ProblemException.class, () -> parse(body)).code();
    }

    private static String order(String memberId, String amount, String coupon, String items) {
        return "{\"memberId\":%s,\"amount\":%s,\"couponDiscount\":%s,\"items\":[%s]}"
                .formatted(memberId, amount, coupon, items);
    }

    private static String item(String itemRef, long listAmount, long productDiscount) {
        return "{\"itemRef\":\"%s\",\"listAmount\":%d,\"productDiscount\":%d}"
                .formatted(itemRef, listAmount, productDiscount);
    }

    @Test
    void acceptsSampleAndBoundaries() {
        assertThat(parse(SAMPLE).items()).extracting(OrderContent.Item::itemRef).containsExactly("A", "B");
        assertThat(parse(order("1", "1000", "0", "")).items()).isEmpty();
        assertThat(parse(order("1", String.valueOf(MAX), "0", item("A", MAX, 0))).amount()).isEqualTo(MAX);
        // 64자는 코드 포인트로 센다
        assertThat(parse(order("1", "10", "0", item("😀".repeat(64), 10, 0))).items()).hasSize(1);
        // 전액 할인 품목
        assertThat(parse(order("1", "10", "0", item("A", 10, 0) + "," + item("B", 5, 5))).items()).hasSize(2);
        String hundred = IntStream.range(0, 100).mapToObj(i -> item("i" + i, 1, 0)).collect(Collectors.joining(","));
        assertThat(parse(order("1", "100", "0", hundred)).items()).hasSize(100);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "null",
            "[]",
            "{",
            "{\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":null}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[null]}",
            "{\"memberId\":0,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":-1,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":0,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":-1,\"items\":[]}",
            "{\"memberId\":1,\"amount\":9223372036854775808,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":true,\"amount\":10,\"couponDiscount\":0,\"items\":[]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[]} {}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,\"items\":[{\"listAmount\":10,\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":1,\"listAmount\":10,\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"productDiscount\":0}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"listAmount\":10}]}",
            "{\"memberId\":1,\"amount\":10,\"couponDiscount\":0,"
                    + "\"items\":[{\"itemRef\":\"A\",\"listAmount\":10,\"productDiscount\":0,\"x\":1}]}",
    })
    void rejectsMalformedBody(String body) {
        assertThat(rejection(body)).isEqualTo(Problems.Code.INVALID_REQUEST);
    }

    @Test
    void rejectsInvalidItems() {
        for (String items : new String[] {
                item("", 10, 0), item("   ", 10, 0), item("a".repeat(65), 10, 0), item("\\ud800", 10, 0),
                item("A", 5, 0) + "," + item("A", 5, 0), item("A", 0, 0), item("A", 10, -1), item("A", 10, 11)}) {
            assertThat(rejection(order("1", "10", "0", items))).as(items).isEqualTo(Problems.Code.INVALID_REQUEST);
        }
    }

    @Test
    void rejectsMismatchedTotals() {
        assertThat(rejection(order("1", "11", "0", item("A", 10, 0)))).isEqualTo(Problems.Code.AMOUNT_MISMATCH);
        assertThat(rejection(order("1", "10", "1", item("A", 10, 0)))).isEqualTo(Problems.Code.AMOUNT_MISMATCH);
        // 쿠폰이 합보다 크다
        assertThat(rejection(order("1", "1", "11", item("A", 10, 0)))).isEqualTo(Problems.Code.AMOUNT_MISMATCH);
        // 할인 후 합이 Long.MAX_VALUE + 1
        assertThat(rejection(order("1", "10", "0", item("A", MAX, 0) + "," + item("B", 1, 0))))
                .isEqualTo(Problems.Code.AMOUNT_MISMATCH);
        // 품목 없이 쿠폰 1원
        assertThat(rejection(order("1", "10", "1", ""))).isEqualTo(Problems.Code.AMOUNT_MISMATCH);
    }

    @Test
    void sameContentIgnoresItemOrder() {
        OrderContent base = parse(order("1", "30", "0", item("a", 10, 0) + "," + item("b", 20, 0)));

        assertThat(base.sameAs(parse(order("1", "30", "0", item("b", 20, 0) + "," + item("a", 10, 0))))).isTrue();
        assertThat(base.sameAs(parse(order("1", "30", "0", item("A", 10, 0) + "," + item("b", 20, 0))))).isFalse();
        assertThat(base.sameAs(parse(order("2", "30", "0", item("a", 10, 0) + "," + item("b", 20, 0))))).isFalse();
        assertThat(base.sameAs(parse(order("1", "29", "1", item("a", 10, 0) + "," + item("b", 20, 0))))).isFalse();
        assertThat(base.sameAs(parse(order("1", "30", "0", item("a", 11, 1) + "," + item("b", 20, 0))))).isFalse();
        assertThat(base.sameAs(parse(order("1", "30", "0", "")))).isFalse();
    }
}
