package com.paymentlab.ops.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.paymentlab.ops.metrics.SnapshotGroup.Cadence;
import com.paymentlab.recovery.application.RecoveryWorker;
import com.paymentlab.shared.Channel;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 규칙과 대시보드가 앱의 실제 수집 결과와 맞는지(설계 M-18), 태그에 식별자가 없는지(M-16) 확인한다.
 * 지표 이름이 바뀌면 화면과 알림이 조용히 비므로, 저장소의 파일을 그대로 읽어 견준다.
 */
// 테스트에서는 지표 내보내기가 기본으로 꺼지므로 켜야 Prometheus 경로가 생긴다
@AutoConfigureMetrics
// 주문 서비스 주소가 있어야 결제 이벤트 지표가 생긴다. 전송 스레드는 끄므로 이 주소로 보내지 않는다
@TestPropertySource(properties = {"payment.outbox.order-service-url=http://127.0.0.1:1",
        "payment.outbox.order-service-token=test-event-token", "payment.outbox.sender-enabled=false"})
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MonitoringNamesTest extends IntegrationTest {

    private static final Path RULES = Path.of("monitoring/prometheus/rules/payment-lab.rules.yml");
    private static final Path DASHBOARD = Path.of("monitoring/grafana/dashboards/payment-lab.json");

    /** 앱이 내는 지표의 접두사. */
    private static final Pattern APP_METRIC =
            Pattern.compile("\\b(payment|settlement|point|mysql|hikaricp|http_server)_[a-z_]+\\b");
    /** {@code label_values(지표, 라벨)} 형식의 대시보드 변수 질의. */
    private static final Pattern LABEL_VALUES = Pattern.compile("label_values\\(\\s*([a-zA-Z_:][a-zA-Z0-9_:]*)");
    private static final Pattern SAMPLE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(\\{(.*)})? ");
    private static final Pattern LABEL = Pattern.compile("([a-zA-Z_][a-zA-Z0-9_]*)=\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern SELECTOR = Pattern.compile("\\b([a-zA-Z_:][a-zA-Z0-9_:]*)\\b(\\{[^}]*})?");
    private static final Set<String> KEYWORDS =
            Set.of("and", "or", "unless", "bool", "offset", "by", "without", "on", "ignoring", "group_left",
                    "group_right");

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final long MEMBER_ID = 987654321L;
    private static final String TERMINAL_ID = "T-METRIC-1";
    private static final String OPERATOR_ID = "op-metric-1";
    /** 작은 ID는 태그의 다른 숫자와 구분되지 않으므로 결제 ID가 눈에 띄는 값에서 시작하게 한다. */
    private static final long PAYMENT_ID_BASE = 770000001L;
    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    @LocalServerPort
    int serverPort;
    @LocalManagementPort
    int managementPort;

    @Autowired
    private MetricsSnapshotRefresher refresher;
    @Autowired
    private RecoveryWorker worker;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void everyReferencedMetricExists() throws Exception {
        runScenario();
        Set<String> scraped = seriesNames(scrape());

        Set<String> referenced = new LinkedHashSet<>();
        for (String expr : allExpressions()) {
            Matcher matcher = APP_METRIC.matcher(expr);
            while (matcher.find()) {
                referenced.add(matcher.group());
            }
        }

        // 정규식이나 파일 읽기가 빗나가 빈 목록을 통과시키지 않게 한다
        assertThat(referenced).hasSizeGreaterThanOrEqualTo(20);
        assertThat(scraped).containsAll(referenced);
    }

    @Test
    void onlyKnownPrometheusOwnMetrics() throws IOException {
        Set<String> others = new LinkedHashSet<>();
        for (String expr : allExpressions()) {
            for (String name : metricNames(expr)) {
                if (!APP_METRIC.matcher(name).matches()) {
                    others.add(name);
                }
            }
        }

        assertThat(others).containsExactlyInAnyOrder("up", "ALERTS");
    }

    @Test
    void noIdentifiersInTags() throws Exception {
        Map<String, String> identifiers = runScenario();

        String scraped = scrape();
        List<String> labelValues = new ArrayList<>();
        scraped.lines().filter(line -> !line.startsWith("#")).forEach(line -> {
            Matcher matcher = LABEL.matcher(line);
            while (matcher.find()) {
                labelValues.add(matcher.group(2));
            }
        });

        // 태그를 실제로 읽었는지 확인한다
        assertThat(labelValues).contains("A", "POS", "/v1/payments", "/v1/payments/{id}/cancel",
                "/v1/ops/recovery-tasks");
        identifiers.forEach((value, kind) -> assertThat(labelValues)
                .as("%s(%s)", kind, value)
                .noneMatch(label -> label.contains(value)));
    }

    /** provider·channel 태그가 있는 지표를 쓰는 패널은 모두 그 변수로 거른다(설계 5.11). */
    @Test
    void dashboardFiltersByVariables() throws Exception {
        runScenario();
        Map<String, Set<String>> labels = labelNames(scrape());
        List<String> exprs = expressions(dashboard());

        int filtered = 0;
        for (String expr : exprs) {
            Matcher matcher = SELECTOR.matcher(expr);
            while (matcher.find()) {
                Set<String> names = labels.getOrDefault(matcher.group(1), Set.of());
                String selector = matcher.group(2) == null ? "" : matcher.group(2);
                for (String variable : List.of("provider", "channel")) {
                    String filter = variable + "=~\"$" + variable + "\"";
                    if (names.contains(variable)) {
                        assertThat(selector).as("%s in %s", matcher.group(1), expr).contains(filter);
                        filtered++;
                    } else if (matcher.group(2) != null) {
                        assertThat(selector).as("%s in %s", matcher.group(1), expr).doesNotContain(filter);
                    }
                }
            }
        }
        assertThat(filtered).isGreaterThanOrEqualTo(10);
    }

    @Test
    void dashboardPanelsHaveUniqueIdsAndDoNotOverlap() throws IOException {
        JsonNode dashboard = dashboard();
        assertThat(dashboard.path("uid").asString()).isEqualTo("payment-lab");
        assertThat(dashboard.path("editable").asBoolean()).isFalse();

        Set<Integer> ids = new LinkedHashSet<>();
        Set<String> cells = new LinkedHashSet<>();
        for (JsonNode panel : dashboard.path("panels")) {
            assertThat(ids.add(panel.path("id").asInt())).as("패널 ID %s", panel.path("id")).isTrue();
            JsonNode grid = panel.path("gridPos");
            int x = grid.path("x").asInt();
            int y = grid.path("y").asInt();
            int width = grid.path("w").asInt();
            int height = grid.path("h").asInt();
            assertThat(x + width).as(panel.path("title").asString()).isBetween(1, 24);
            for (int column = x; column < x + width; column++) {
                for (int row = y; row < y + height; row++) {
                    assertThat(cells.add(column + ":" + row))
                            .as("패널이 겹칩니다: %s", panel.path("title").asString()).isTrue();
                }
            }
        }
        assertThat(ids).isNotEmpty();
    }

    /**
     * 결제(승인·거절·포인트 복합·POS), 취소, 미확정 후 복구, 운영 API 호출, 정산 행을 만든 뒤 두 간격의 집계를 갱신한다.
     *
     * @return 시나리오에서 실제로 쓰인 식별자. 값 → 종류
     */
    private Map<String, String> runScenario() throws Exception {
        jdbcTemplate.execute("ALTER TABLE payment AUTO_INCREMENT = " + PAYMENT_ID_BASE);
        testOrders.create("O-METRIC-APPROVE", Channel.ONLINE, MEMBER_ID, 80_000);
        testOrders.create("O-METRIC-DECLINE", Channel.ONLINE, MEMBER_ID, 80_000);
        testOrders.create("O-METRIC-COMPOSITE", Channel.ONLINE, MEMBER_ID, 100_000);
        testOrders.create("O-METRIC-UNKNOWN", Channel.ONLINE, MEMBER_ID, 80_000);
        testOrders.create("O-METRIC-POS", Channel.POS, 80_000);
        testPoints.earn(MEMBER_ID, 20_000, testTime.now().plus(Duration.ofDays(30)));
        String[] member = TestCallers.headers(TestCallers.member(MEMBER_ID));
        String[] terminal = TestCallers.headers(TestCallers.terminal(TERMINAL_ID));

        long approved = pay(member, "K-METRIC-APPROVE", "O-METRIC-APPROVE", "ONLINE", "mock-approve", "PAID",
                card(80_000));
        long declined = pay(member, "K-METRIC-DECLINE", "O-METRIC-DECLINE", "ONLINE", "mock-decline", "FAILED",
                card(80_000));
        long composite = pay(member, "K-METRIC-COMPOSITE", "O-METRIC-COMPOSITE", "ONLINE", "mock-approve", "PAID",
                card(80_000) + ",{\"method\":\"POINT\",\"amount\":20000}");
        long pos = pay(terminal, "K-METRIC-POS", "O-METRIC-POS", "POS", "mock-approve", "PAID", card(80_000));

        HttpResponse<String> canceled = send(request(serverPort, "/v1/payments/" + approved + "/cancel")
                .headers(member)
                .header("Idempotency-Key", "K-METRIC-CANCEL")
                .POST(HttpRequest.BodyPublishers.noBody()));
        assertThat(canceled.statusCode()).as(canceled.body()).isEqualTo(200);

        // Mock이 승인을 저장한 뒤 read timeout(2초)보다 늦게 답해 미확정이 되고, 복구가 조회로 확정한다
        long unknown = pay(member, "K-METRIC-UNKNOWN", "O-METRIC-UNKNOWN", "ONLINE", "mock-delay-3000", "UNKNOWN",
                card(80_000));
        testTime.advance(Duration.ofMinutes(1));
        assertThat(worker.runOnce("metric-worker")).isEqualTo(1);
        assertThat(status(unknown)).isEqualTo("PAID");

        HttpResponse<String> ops = send(request(serverPort, "/v1/ops/recovery-tasks")
                .header("X-Ops-Token", OPS_TOKEN)
                .header("X-Operator-Id", OPERATOR_ID));
        assertThat(ops.statusCode()).isEqualTo(200);

        insertSettlementRows();
        refresher.refresh(Cadence.FAST);
        refresher.refresh(Cadence.SLOW);

        Map<String, String> identifiers = new LinkedHashMap<>();
        for (String orderRef : jdbcTemplate.queryForList("SELECT order_ref FROM orders", String.class)) {
            identifiers.put(orderRef, "주문 참조");
        }
        for (long paymentId : List.of(approved, declined, composite, pos, unknown)) {
            assertThat(paymentId).isGreaterThanOrEqualTo(PAYMENT_ID_BASE);
            identifiers.put(String.valueOf(paymentId), "결제 ID");
        }
        identifiers.put(TERMINAL_ID, "단말 ID");
        identifiers.put(String.valueOf(MEMBER_ID), "회원 ID");
        identifiers.put(OPERATOR_ID, "운영자 ID");
        List<String> externalIds = jdbcTemplate.queryForList(
                "SELECT ext_tx_id FROM payment_attempt WHERE ext_tx_id IS NOT NULL", String.class);
        assertThat(externalIds).hasSizeGreaterThanOrEqualTo(5);
        externalIds.forEach(id -> identifiers.put(id, "외부 거래 ID"));
        identifiers.put(OPS_TOKEN, "운영 비밀값");
        identifiers.put(ONLINE_TOKEN, "온라인 비밀값");
        identifiers.put(POS_TOKEN, "POS 비밀값");
        identifiers.put(declineCode(), "거절 코드");
        for (String authToken : List.of("mock-approve", "mock-decline", "mock-delay-3000")) {
            identifiers.put(authToken, "결제 인증 토큰");
        }
        return identifiers;
    }

    private static String card(long amount) {
        return "{\"method\":\"CARD\",\"amount\":" + amount + "}";
    }

    private long pay(String[] caller, String key, String orderRef, String channel, String token,
            String expectedStatus, String legs) throws Exception {
        String body = "{\"orderRef\":\"%s\",\"channel\":\"%s\",\"legs\":[%s],\"authToken\":\"%s\"}"
                .formatted(orderRef, channel, legs, token);
        HttpResponse<String> response = send(request(serverPort, "/v1/payments")
                .headers(caller)
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        JsonNode view = json.readTree(response.body());
        assertThat(view.path("status").asString()).as(response.body()).isEqualTo(expectedStatus);
        return view.path("paymentId").asLong();
    }

    private String status(long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payment WHERE id = ?", String.class, paymentId);
    }

    /** Mock이 거절하며 남긴 코드. */
    private static String declineCode() throws SQLException {
        try (Connection connection = mockDbConnection("mockpg");
                ResultSet rows = connection.createStatement().executeQuery(
                        "SELECT decline_code FROM mock_authorization WHERE decline_code IS NOT NULL")) {
            assertThat(rows.next()).isTrue();
            return rows.getString(1);
        }
    }

    /** 대사를 돌리지 않고, 정산 지표가 생기도록 이슈·스케줄·대사 행을 넣는다. */
    private void insertSettlementRows() {
        LocalDateTime now = LocalDateTime.ofInstant(testTime.now(), ZoneOffset.UTC);
        jdbcTemplate.update("""
                INSERT INTO reconciliation_issue (stage, source_ref, issue_type, status, provider, difference,
                    business_date, first_seen_at, last_seen_at, opened_at, resolved_at, version)
                VALUES ('DEPOSIT', 'METRIC:1', 'DEPOSIT_SHORT', 'OPEN', 'A', 100, ?, ?, ?, ?, NULL, 0),
                       ('DEPOSIT', 'METRIC:2', 'AMOUNT_MISMATCH', 'RESOLVED', 'A', NULL, ?, ?, ?, ?, ?, 0)""",
                DAY, now, now, now, DAY, now, now, now.minusMinutes(1), now);
        jdbcTemplate.update("""
                INSERT INTO settlement_schedule_day (business_date, status, attempts, next_attempt_at, opened_at)
                VALUES (?, 'OPEN', 0, ?, ?)""", DAY.minusDays(1), now, now);
        jdbcTemplate.update("""
                INSERT INTO settlement_job_run (job_type, business_date, scope, status, lease_until, triggered_by,
                    reason, started_at)
                VALUES ('RECONCILE', ?, '*', 'SUCCEEDED', ?, 'ops', '테스트', ?)""", DAY, now, now);
    }

    private String scrape() throws IOException, InterruptedException {
        HttpResponse<String> response = send(request(managementPort, "/actuator/prometheus"));
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }

    private static HttpRequest.Builder request(int port, String path) {
        // 관리 포트는 127.0.0.1에만 묶이므로 localhost 대신 주소를 그대로 쓴다
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(TIMEOUT);
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Set<String> seriesNames(String scraped) {
        return labelNames(scraped).keySet();
    }

    /** 수집 결과의 시계열 이름과 그 라벨 이름. */
    private static Map<String, Set<String>> labelNames(String scraped) {
        Map<String, Set<String>> result = new HashMap<>();
        scraped.lines().forEach(line -> {
            Matcher sample = SAMPLE.matcher(line);
            if (!sample.find()) {
                return;
            }
            Set<String> names = result.computeIfAbsent(sample.group(1), name -> new LinkedHashSet<>());
            if (sample.group(3) != null) {
                Matcher label = LABEL.matcher(sample.group(3));
                while (label.find()) {
                    names.add(label.group(1));
                }
            }
        });
        return result;
    }

    /** 규칙의 식과 대시보드의 식·변수 질의. */
    private List<String> allExpressions() throws IOException {
        List<String> result = new ArrayList<>(ruleExpressions());
        JsonNode dashboard = dashboard();
        List<String> panelExpressions = expressions(dashboard);
        assertThat(panelExpressions).isNotEmpty();
        result.addAll(panelExpressions);
        for (JsonNode variable : dashboard.path("templating").path("list")) {
            Matcher matcher = LABEL_VALUES.matcher(variable.path("query").asString());
            assertThat(matcher.find()).as("변수 질의 %s", variable.path("name")).isTrue();
            result.add(matcher.group(1));
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<String> ruleExpressions() throws IOException {
        Map<String, Object> root = new Yaml().load(Files.readString(RULES));
        List<String> result = new ArrayList<>();
        for (Map<String, Object> group : (List<Map<String, Object>>) root.get("groups")) {
            for (Map<String, Object> rule : (List<Map<String, Object>>) group.get("rules")) {
                result.add((String) rule.get("expr"));
            }
        }
        assertThat(result).isNotEmpty();
        return result;
    }

    private JsonNode dashboard() throws IOException {
        return json.readTree(Files.readString(DASHBOARD));
    }

    /** 대시보드의 모든 {@code expr} 값. */
    private static List<String> expressions(JsonNode node) {
        List<String> result = new ArrayList<>();
        node.findValues("expr").forEach(expr -> result.add(expr.asString()));
        return result;
    }

    /** PromQL에서 지표 이름만 남긴다. 문자열, 선택자, 범위, 라벨 목록, 함수 이름, 예약어를 뺀다. */
    private static Set<String> metricNames(String expr) {
        String stripped = expr
                .replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "")
                .replaceAll("\\{[^}]*}", "")
                .replaceAll("\\[[^]]*]", "")
                .replaceAll("\\b(by|without|on|ignoring|group_left|group_right)\\s*\\([^)]*\\)", " ");
        Set<String> result = new LinkedHashSet<>();
        Matcher matcher = Pattern.compile("\\b[a-zA-Z_:][a-zA-Z0-9_:]*\\b(?![a-zA-Z0-9_:]|\\s*\\()")
                .matcher(stripped);
        while (matcher.find()) {
            if (!KEYWORDS.contains(matcher.group())) {
                result.add(matcher.group());
            }
        }
        return result;
    }
}
