package com.paymentlab.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 테스트가 직접 만드는 기대 해시(4c 설계 6장). 앱의 해시 코드를 부르지 않고 설계 5.7의 형식을 따로 구현한다. 같은
 * 코드를 쓰면 형식이 틀려도 테스트가 통과하기 때문이다.
 */
public final class ExpectedSnapshot {

    private final String runLine;
    private final List<GroupRows> groups = new ArrayList<>();
    private final List<Row> adjustments = new ArrayList<>();

    private ExpectedSnapshot(LocalDate businessDate, int revision, String policyVersion) {
        this.runLine = join("RUN", businessDate, revision, policyVersion);
    }

    public static ExpectedSnapshot of(LocalDate businessDate, int revision, String policyVersion) {
        return new ExpectedSnapshot(businessDate, revision, policyVersion);
    }

    public ExpectedSnapshot group(String provider, String payoutGroupId, LocalDate expectedDate, String payoutStatus,
            long purchaseSum, long refundSum, long ourNet, String feeRate, long ourFee, long payoutNet, long payoutFee,
            long payoutGross, long expectedDeposit, int closedIssueCount) {
        String rate = feeRate == null ? null : new BigDecimal(feeRate).setScale(6).toPlainString();
        groups.add(new GroupRows(provider, payoutGroupId,
                join("G", provider, payoutGroupId, expectedDate, payoutStatus, purchaseSum, refundSum, ourNet, rate,
                        ourFee, payoutNet, payoutFee, payoutGross, expectedDeposit, closedIssueCount),
                new ArrayList<>()));
        return this;
    }

    /** 직전에 더한 그룹의 구성 거래. */
    public ExpectedSnapshot line(String externalAcquisitionId, String requestId, String kind, long resultAmount,
            Long requestAmount, boolean counted, String exclusion) {
        groups.getLast().lines().add(new Row(externalAcquisitionId, join("L", externalAcquisitionId, requestId, kind,
                resultAmount, requestAmount, counted ? "1" : "0", exclusion)));
        return this;
    }

    public ExpectedSnapshot adjustment(String adjustmentRef, String provider, String payoutGroupId,
            String externalAcquisitionId, long amount, String reason) {
        adjustments.add(new Row(adjustmentRef,
                join("A", adjustmentRef, provider, payoutGroupId, externalAcquisitionId, amount, reason)));
        return this;
    }

    public String text() {
        StringBuilder text = new StringBuilder("PAYMENTLAB-SETTLEMENT-SNAPSHOT/1\n").append(runLine);
        groups.stream()
                .sorted(Comparator.comparing((GroupRows group) -> bytes(group.provider()))
                        .thenComparing(group -> bytes(group.payoutGroupId())))
                .forEach(group -> {
                    text.append(group.text());
                    group.lines().stream().sorted(Comparator.comparing(row -> bytes(row.key())))
                            .forEach(row -> text.append(row.text()));
                });
        adjustments.stream().sorted(Comparator.comparing(row -> bytes(row.key())))
                .forEach(row -> text.append(row.text()));
        return text.toString();
    }

    public String hash() {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** CLOSED 회차마다 저장된 항목·행을 SQL로 읽어 다시 해시한 값이 저장된 해시와 같은지 확인한다. */
    public static void assertStoredHashesMatch(JdbcTemplate jdbc) {
        List<StoredRun> runs = jdbc.query("SELECT id, business_date, revision, policy_version, snapshot_hash,"
                        + " item_count FROM settlement_run WHERE status = 'CLOSED' ORDER BY id",
                (rs, rowNum) -> new StoredRun(rs.getLong("id"), rs.getObject("business_date", LocalDate.class),
                        rs.getInt("revision"), rs.getString("policy_version"), rs.getString("snapshot_hash"),
                        rs.getInt("item_count")));
        for (StoredRun run : runs) {
            ExpectedSnapshot expected = of(run.businessDate(), run.revision(), run.policyVersion());
            List<Long> itemIds = jdbc.queryForList("SELECT id FROM settlement_item WHERE run_id = ? ORDER BY id",
                    Long.class, run.id());
            itemIds.forEach(itemId -> addStoredItem(jdbc, expected, itemId));
            assertThat(itemIds).as("회차 %d의 항목 수", run.id()).hasSize(run.itemCount());
            assertThat(run.snapshotHash()).as("회차 %d의 저장된 해시", run.id()).isEqualTo(expected.hash());
        }
    }

    private static void addStoredItem(JdbcTemplate jdbc, ExpectedSnapshot expected, long itemId) {
        jdbc.query("SELECT * FROM settlement_item WHERE id = ?", rs -> {
            if ("ADJUSTMENT".equals(rs.getString("kind"))) {
                expected.adjustment(rs.getString("adjustment_ref"), rs.getString("provider"),
                        rs.getString("payout_group_id"), rs.getString("external_acquisition_id"), rs.getLong("amount"),
                        rs.getString("reason"));
                return;
            }
            expected.group(rs.getString("provider"), rs.getString("payout_group_id"),
                    rs.getObject("expected_date", LocalDate.class), rs.getString("payout_status"),
                    rs.getLong("purchase_sum"), rs.getLong("refund_sum"), rs.getLong("our_net"),
                    rs.getBigDecimal("fee_rate").toPlainString(), rs.getLong("our_fee"), rs.getLong("payout_net"),
                    rs.getLong("payout_fee"), rs.getLong("payout_gross"), rs.getLong("expected_deposit"),
                    rs.getInt("closed_issue_count"));
        }, itemId);
        jdbc.query("SELECT * FROM settlement_item_line WHERE item_id = ? ORDER BY id", rs -> {
            expected.line(rs.getString("external_acquisition_id"), rs.getString("request_id"), rs.getString("kind"),
                    rs.getLong("result_amount"), rs.getObject("request_amount", Long.class),
                    rs.getBoolean("counted"), rs.getString("exclusion"));
        }, itemId);
    }

    /** 부호 없는 바이트 순은 16진수 문자열의 사전순과 같다. */
    private static String bytes(String value) {
        return HexFormat.of().formatHex(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String join(Object... fields) {
        return java.util.Arrays.stream(fields)
                .map(field -> Objects.toString(field, "")
                        .replace("\\", "\\\\")
                        .replace("|", "\\|")
                        .replace("\n", "\\n")
                        .replace("\r", "\\r"))
                .collect(Collectors.joining("|", "", "\n"));
    }

    private record Row(String key, String text) {
    }

    private record GroupRows(String provider, String payoutGroupId, String text, List<Row> lines) {
    }

    private record StoredRun(long id, LocalDate businessDate, int revision, String policyVersion, String snapshotHash,
            int itemCount) {
    }
}
