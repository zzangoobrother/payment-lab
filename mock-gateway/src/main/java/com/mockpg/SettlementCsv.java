package com.mockpg;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 원천 파일 CSV(UTF-8, 줄바꿈 \n, RFC 4180 인용). 머리행, 컬럼 이름 행, 데이터 행, 꼬리행 순이다.
 */
final class SettlementCsv {

    /** 데이터 행 하나. amount는 꼬리행의 합계에 쓴다. */
    record Line(long amount, List<String> fields) {
    }

    private SettlementCsv() {
    }

    static byte[] write(String type, String source, LocalDate businessDate, List<String> columns, List<Line> lines) {
        return write(List.of("HEADER", type, source, businessDate.toString()), columns, lines);
    }

    /** 머리행에 최종본 표시(FINAL·PARTIAL)를 더한 형식이다. */
    static byte[] write(String type, String source, LocalDate businessDate, String completeness,
            List<String> columns, List<Line> lines) {
        return write(List.of("HEADER", type, source, businessDate.toString(), completeness), columns, lines);
    }

    private static byte[] write(List<String> header, List<String> columns, List<Line> lines) {
        StringBuilder csv = new StringBuilder();
        append(csv, header);
        append(csv, columns);
        // 부호가 섞이면 중간값만 넘칠 수 있으므로 전부 더한 뒤 long 범위인지 본다
        BigInteger amountSum = BigInteger.ZERO;
        for (Line line : lines) {
            append(csv, line.fields());
            amountSum = amountSum.add(BigInteger.valueOf(line.amount()));
        }
        append(csv, List.of("TRAILER", Integer.toString(lines.size()), Long.toString(amountSum.longValueExact())));
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 쉼표·큰따옴표·줄바꿈이 든 값은 큰따옴표로 감싸고 안의 큰따옴표는 두 번 쓴다. null은 빈 칸이다. */
    static String field(String value) {
        if (value == null) {
            return "";
        }
        if (value.chars().noneMatch(c -> c == ',' || c == '"' || c == '\r' || c == '\n')) {
            return value;
        }
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static void append(StringBuilder csv, List<String> fields) {
        csv.append(fields.stream().map(SettlementCsv::field).collect(Collectors.joining(","))).append('\n');
    }
}
