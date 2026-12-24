package com.mockpg;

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
        StringBuilder csv = new StringBuilder();
        append(csv, List.of("HEADER", type, source, businessDate.toString()));
        append(csv, columns);
        long amountSum = 0;
        for (Line line : lines) {
            append(csv, line.fields());
            amountSum = Math.addExact(amountSum, line.amount());
        }
        append(csv, List.of("TRAILER", Integer.toString(lines.size()), Long.toString(amountSum)));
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
