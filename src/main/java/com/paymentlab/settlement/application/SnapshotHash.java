package com.paymentlab.settlement.application;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * 회차의 스냅샷 해시(4c 설계 5.7). 저장한 값을 정해진 텍스트로 만들어 SHA-256을 구한다. 형식을 바꾸면 첫 줄의
 * 번호를 올린다.
 */
public final class SnapshotHash {

    private static final String HEADER = "PAYMENTLAB-SETTLEMENT-SNAPSHOT/1";
    private static final int FEE_RATE_SCALE = 6;

    private SnapshotHash() {
    }

    public record Run(LocalDate businessDate, int revision, String policyVersion) {
    }

    public record Group(String provider, String payoutGroupId, LocalDate expectedDate, String payoutStatus,
            long purchaseSum, long refundSum, long ourNet, BigDecimal feeRate, long ourFee, long payoutNet,
            long payoutFee, long payoutGross, long expectedDeposit, int closedIssueCount, List<Line> lines) {
    }

    public record Line(String externalAcquisitionId, String requestId, String kind, long resultAmount,
            Long requestAmount, boolean counted, String exclusion) {
    }

    public record Adjustment(String adjustmentRef, String provider, String payoutGroupId,
            String externalAcquisitionId, long amount, String reason) {
    }

    public static String of(Run run, List<Group> groups, List<Adjustment> adjustments) {
        return sha256(text(run, groups, adjustments));
    }

    /** 입력 순서와 무관하게 정렬해 만든다. */
    public static String text(Run run, List<Group> groups, List<Adjustment> adjustments) {
        StringBuilder text = new StringBuilder(HEADER).append('\n');
        row(text, "RUN", run.businessDate(), run.revision(), run.policyVersion());
        groups.stream()
                .sorted(byBytes(Group::provider).thenComparing(byBytes(Group::payoutGroupId)))
                .forEach(group -> group(text, group));
        adjustments.stream().sorted(byBytes(Adjustment::adjustmentRef)).forEach(adjustment -> row(text, "A",
                adjustment.adjustmentRef(), adjustment.provider(), adjustment.payoutGroupId(),
                adjustment.externalAcquisitionId(), adjustment.amount(), adjustment.reason()));
        return text.toString();
    }

    /** UTF-8 바이트의 SHA-256. 소문자 16진수 64자다. */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void group(StringBuilder text, Group group) {
        String feeRate = group.feeRate() == null ? null : group.feeRate().setScale(FEE_RATE_SCALE).toPlainString();
        row(text, "G", group.provider(), group.payoutGroupId(), group.expectedDate(), group.payoutStatus(),
                group.purchaseSum(), group.refundSum(), group.ourNet(), feeRate, group.ourFee(), group.payoutNet(),
                group.payoutFee(), group.payoutGross(), group.expectedDeposit(), group.closedIssueCount());
        group.lines().stream().sorted(byBytes(Line::externalAcquisitionId)).forEach(line -> row(text, "L",
                line.externalAcquisitionId(), line.requestId(), line.kind(), line.resultAmount(),
                line.requestAmount(), line.counted() ? "1" : "0", line.exclusion()));
    }

    /** UTF-8 바이트의 부호 없는 사전순. String.compareTo는 UTF-16 단위라 보충 문자에서 순서가 다르다. */
    private static <T> Comparator<T> byBytes(Function<T, String> key) {
        return Comparator.comparing(value -> key.apply(value).getBytes(StandardCharsets.UTF_8),
                Arrays::compareUnsigned);
    }

    /** 값을 '|'로 잇고 LF로 끝낸다. 비어 있는 값은 빈 문자열이다. */
    private static void row(StringBuilder text, Object... values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                text.append('|');
            }
            text.append(escape(Objects.toString(values[i], "")));
        }
        text.append('\n');
    }

    /** '\'를 먼저 바꿔야 뒤에서 넣는 '\'가 다시 바뀌지 않는다. */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("|", "\\|").replace("\n", "\\n").replace("\r", "\\r");
    }
}
