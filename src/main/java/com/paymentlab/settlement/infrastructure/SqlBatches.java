package com.paymentlab.settlement.infrastructure;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 거래 수에 비례하는 SQL을 정해진 크기로 나눈다(5c 설계 5.1). 결과에는 영향이 없다.
 *
 * <p><b>묶음 IN 조회의 실행 계획:</b> 대량 적재 직후에는 InnoDB의 저장된 통계가 0행일 수 있다. 그러면 옵티마이저가
 * 묶음마다 테이블 전체나 결제사 접두 전체를 읽는다. 그래서 묶음 IN 조회는 읽을 인덱스를 {@code FORCE INDEX}(또는
 * {@code INDEX} 옵티마이저 힌트)로 정하고, 조인이 있으면 {@code STRAIGHT_JOIN}(또는 {@code JOIN_FIXED_ORDER})으로
 * 키를 받는 테이블부터 읽게 한다. 힌트는 행과 순서를 바꾸지 않는다. {@code BatchPlanTest}가 계획을 확인한다.
 */
public final class SqlBatches {

    /** IN 목록의 키와 여러 행 INSERT의 행 수 상한. */
    public static final int SIZE = 500;

    private SqlBatches() {
    }

    /** 순서를 유지해 SIZE개씩 나눈다. 빈 입력이면 빈 목록이라 문장을 보내지 않게 된다. */
    public static <T> List<List<T>> split(Collection<T> items) {
        return split(items, SIZE);
    }

    /** 순서를 유지해 size개씩 나눈다. 트랜잭션 크기처럼 설정에서 온 크기로 나눌 때 쓴다. */
    public static <T> List<List<T>> split(Collection<T> items, int size) {
        List<T> all = List.copyOf(items);
        List<List<T>> batches = new ArrayList<>();
        for (int from = 0; from < all.size(); from += size) {
            batches.add(all.subList(from, Math.min(from + size, all.size())));
        }
        return batches;
    }

    /** "?,?,?" */
    public static String placeholders(int count) {
        return String.join(",", Collections.nCopies(count, "?"));
    }

    /**
     * SIZE행씩 여러 행 INSERT를 보낸다. 자동 증가 ID는 rows의 순서를 따른다. 값에는 null이 있을 수 있다.
     *
     * @param rows 각 행의 값. columns와 순서가 같다
     */
    public static void insert(JdbcTemplate jdbc, String table, List<String> columns, List<Object[]> rows) {
        String row = "(" + placeholders(columns.size()) + ")";
        String head = "INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES ";
        for (List<Object[]> batch : split(rows)) {
            jdbc.update(head + String.join(",", Collections.nCopies(batch.size(), row)),
                    batch.stream().flatMap(Arrays::stream).toArray());
        }
    }
}
