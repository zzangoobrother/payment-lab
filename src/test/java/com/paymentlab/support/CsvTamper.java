package com.paymentlab.support;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * 원천 CSV 파일을 테스트에서 고치는 도우미. 머리행, 컬럼 이름 행, 데이터 행, 꼬리행 순의 파일을 읽고,
 * {@link #build()}가 꼬리행의 행 수와 금액 합계를 다시 계산한다. 합계는 netAmount 컬럼이 있으면(지급 예정) 그 합이고
 * 없으면 amount의 합이다.
 * 조건에 맞는 데이터 행이 없으면 테스트가 아무것도 바꾸지 않은 채 통과하지 않도록 실패한다.
 */
public final class CsvTamper {

    private List<String> header;
    private final List<String> columns;
    private final List<List<String>> rows;

    private CsvTamper(List<List<String>> lines) {
        this.header = lines.getFirst();
        this.columns = lines.get(1);
        this.rows = new ArrayList<>(lines.subList(2, lines.size() - 1));
    }

    public static CsvTamper of(byte[] file) {
        return new CsvTamper(parse(new String(file, StandardCharsets.UTF_8)));
    }

    /** 조건에 맞는 데이터 행을 모두 지운다. */
    public CsvTamper removeRow(Predicate<List<String>> predicate) {
        if (!rows.removeIf(predicate)) {
            throw new IllegalStateException("지울 행이 없습니다");
        }
        return this;
    }

    /** 조건에 맞는 데이터 행을 모두 바꾼다. */
    public CsvTamper replace(Predicate<List<String>> predicate, UnaryOperator<List<String>> change) {
        boolean replaced = false;
        for (int i = 0; i < rows.size(); i++) {
            if (predicate.test(rows.get(i))) {
                rows.set(i, change.apply(rows.get(i)));
                replaced = true;
            }
        }
        if (!replaced) {
            throw new IllegalStateException("바꿀 행이 없습니다");
        }
        return this;
    }

    public CsvTamper addRow(List<String> row) {
        rows.add(row);
        return this;
    }

    public CsvTamper header(UnaryOperator<List<String>> change) {
        header = change.apply(header);
        return this;
    }

    public byte[] build() {
        int amountColumn = columns.indexOf(columns.contains("netAmount") ? "netAmount" : "amount");
        // 순액은 부호가 섞이므로 중간 합이 아니라 전체 합으로 범위를 본다
        BigInteger amountSum = BigInteger.ZERO;
        for (List<String> row : rows) {
            amountSum = amountSum.add(new BigInteger(row.get(amountColumn)));
        }
        StringBuilder csv = new StringBuilder();
        append(csv, header);
        append(csv, columns);
        rows.forEach(row -> append(csv, row));
        append(csv, List.of("TRAILER", Integer.toString(rows.size()), Long.toString(amountSum.longValueExact())));
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** RFC 4180 인용을 풀어 행 목록으로 읽는다. */
    private static List<List<String>> parse(String text) {
        List<List<String>> lines = new ArrayList<>();
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quoted) {
                if (c != '"') {
                    field.append(c);
                } else if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else {
                    quoted = false;
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',' || c == '\n') {
                fields.add(field.toString());
                field.setLength(0);
                if (c == '\n') {
                    lines.add(fields);
                    fields = new ArrayList<>();
                }
            } else {
                field.append(c);
            }
        }
        return lines;
    }

    private static void append(StringBuilder csv, List<String> fields) {
        csv.append(fields.stream().map(CsvTamper::quote).collect(Collectors.joining(","))).append('\n');
    }

    private static String quote(String value) {
        if (value.chars().noneMatch(c -> c == ',' || c == '"' || c == '\r' || c == '\n')) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
