package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@TestPropertySource(properties = {"mockpg.admin.clock-control-enabled=true", "mockpg.admin.reset-enabled=true",
        "mockpg.admin.fault-injection-enabled=true"})
class SettlementFileControllerTest extends MockDatabaseTest {

    /** 2026-12-18 09:00 KST */
    private static final Instant AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final LocalDate D = LocalDate.parse("2026-12-18");

    private static final String TRANSACTION_COLUMNS =
            "kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt\n";
    private static final String ACQUISITION_COLUMNS =
            "externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,"
                    + "acquisitionDate,payoutGroupId\n";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    MockBusinessDays businessDays;

    @BeforeEach
    void reset() throws Exception {
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        setClock(AT);
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    private void postOk(String path, String body) throws Exception {
        mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is2xxSuccessful());
    }

    /** 시계를 at으로 옮겨 승인한다. requestId는 JSON 문자열 안에 그대로 넣는다. */
    private String approve(String requestId, long amount, Instant at) throws Exception {
        setClock(at);
        MvcResult result = mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":%d,"authToken":"tok","requestedAt":"%s"}
                        """.formatted(requestId, amount, at))).andExpect(status().isOk()).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.extTxId");
    }

    private String cancel(String cancelRequestId, String originalExtTxId, long amount, Instant at) throws Exception {
        setClock(at);
        postOk("/v1/cancellations", """
                {"cancelRequestId":"%s","originalExtTxId":"%s","amount":%d,"requestedAt":"%s"}
                """.formatted(cancelRequestId, originalExtTxId, amount, at));
        return cancelExtTxId(cancelRequestId);
    }

    private String cancelExtTxId(String cancelRequestId) {
        return jdbcTemplate.queryForObject(
                "SELECT cancel_ext_tx_id FROM mock_cancellation WHERE cancel_request_id = ?", String.class,
                cancelRequestId);
    }

    private void claim(String requestId, String kind, String original, String cancelExtTxId, long amount)
            throws Exception {
        postOk("/v1/acquisitions", """
                {"requestId":"%s","kind":"%s","originalExtTxId":"%s","cancelExtTxId":%s,"amount":%d,\
                "merchantId":"M001","businessDate":"%s"}
                """.formatted(requestId, kind, original,
                cancelExtTxId == null ? "null" : "\"" + cancelExtTxId + "\"", amount, D));
    }

    private String externalAcquisitionId(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT external_acquisition_id FROM mock_acquisition WHERE request_id = ?", String.class,
                requestId);
    }

    private String payoutGroupId(String requestId) {
        return jdbcTemplate.queryForObject(
                "SELECT payout_group_id FROM mock_acquisition WHERE request_id = ?", String.class, requestId);
    }

    private MvcResult export(String type, String businessDate) throws Exception {
        return mockMvc.perform(get("/v1/settlement-files/" + type).param("businessDate", businessDate)).andReturn();
    }

    private byte[] bytes(String type, LocalDate date) throws Exception {
        MvcResult result = export(type, date.toString());
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentType()).isEqualTo("text/csv;charset=UTF-8");
        return result.getResponse().getContentAsByteArray();
    }

    private String file(String type, LocalDate date) throws Exception {
        return new String(bytes(type, date), StandardCharsets.UTF_8);
    }

    @Test
    void transactionsFileListsApprovedAndCanceledOfThatDay() throws Exception {
        Instant last = businessDays.endOf(D).minusNanos(1_000);
        Instant next = businessDays.endOf(D);
        String before = approve("before", 100, businessDays.startOf(D).minusNanos(1_000));
        String first = approve("first", 200, businessDays.startOf(D));
        String lastAuth = approve("last", 400, last);
        String cancelLast = cancel("c-last", first, 200, last);
        approve("next", 800, next);
        cancel("c-next", before, 100, next);
        // 거절된 승인과 거절된 취소는 파일에 없다
        setClock(AT);
        postOk("/v1/authorizations", """
                {"requestId":"declined","amount":1,"authToken":"mock-decline","requestedAt":"%s"}
                """.formatted(AT));
        cancel("c-rejected", lastAuth, 401, AT);
        assertThat(jdbcTemplate.queryForMap(
                "SELECT status, reject_code FROM mock_cancellation WHERE cancel_request_id = 'c-rejected'"))
                .containsEntry("status", "REJECTED").containsEntry("reject_code", "AMOUNT_EXCEEDED");
        setClock(businessDays.endOf(D.plusDays(1)));

        // 같은 시각이면 extTxId 순이다("A-C-..."와 "A-{uuid}")
        String authRow = "AUTH,%s,last,,400,2026-12-18T14:59:59.999999Z\n".formatted(lastAuth);
        String cancelRow = "CANCEL,%s,c-last,%s,200,2026-12-18T14:59:59.999999Z\n".formatted(cancelLast, first);
        String sameTime = cancelLast.compareTo(lastAuth) < 0 ? cancelRow + authRow : authRow + cancelRow;
        assertThat(file("transactions", D)).isEqualTo("HEADER,TRANSACTIONS,A,2026-12-18,FINAL\n" + TRANSACTION_COLUMNS
                + "AUTH,%s,first,,200,2026-12-17T15:00:00Z\n".formatted(first)
                + sameTime
                + "TRAILER,3,800\n");
        assertThat(file("transactions", D.plusDays(1)))
                .contains("HEADER,TRANSACTIONS,A,2026-12-19,FINAL\n", ",next,,800,2026-12-18T15:00:00Z\n",
                        ",c-next," + before + ",100,2026-12-18T15:00:00Z\n", "TRAILER,2,900\n");
    }

    @Test
    void heldCancellationIsListedOnConfirmedDate() throws Exception {
        String ext = approve("held", 500, AT);
        postOk("/admin/cancellation-faults",
                "{\"originalExtTxId\":\"%s\",\"action\":\"HOLD\",\"delayMillis\":0}".formatted(ext));
        cancel("c-held", ext, 500, AT);
        setClock(AT.plus(Duration.ofDays(1)));
        postOk("/admin/cancellation-faults/release", "{\"cancelRequestId\":\"c-held\"}");
        setClock(businessDays.endOf(D.plusDays(1)));

        assertThat(file("transactions", D)).doesNotContain("CANCEL,").endsWith("TRAILER,1,500\n");
        assertThat(file("transactions", D.plusDays(1)))
                .contains("CANCEL,%s,c-held,%s,500,2026-12-19T00:00:00Z\n".formatted(cancelExtTxId("c-held"), ext),
                        "TRAILER,1,500\n");
    }

    @Test
    void acquisitionsFileListsResultsByAcquisitionDate() throws Exception {
        String ext = approve("p1", 1000, AT);
        String other = approve("p2", 2000, AT);
        String late = approve("p3", 4000, AT);
        claim("ACQ-1", "PURCHASE", ext, null, 1000);
        claim("ACQ-2", "PURCHASE", other, null, 2000);
        String cancelId = cancel("c1", ext, 1000, AT);
        claim("R-1", "REFUND", ext, cancelId, 1000);
        // 접수 거절은 매입 결과가 아니다
        claim("ACQ-X", "PURCHASE", "A-unknown", null, 9);
        // D+2에 처음 접수한 D의 청구는 D+1의 매입이다
        setClock(businessDays.startOf(D.plusDays(2)));
        claim("ACQ-3", "PURCHASE", late, null, 4000);
        setClock(businessDays.endOf(D.plusDays(2)));

        String group = payoutGroupId("ACQ-1");
        String rows = Stream.of(
                        "%s,ACQ-1,PURCHASE,%s,1000".formatted(externalAcquisitionId("ACQ-1"), ext),
                        "%s,ACQ-2,PURCHASE,%s,2000".formatted(externalAcquisitionId("ACQ-2"), other),
                        "%s,R-1,REFUND,%s,1000".formatted(externalAcquisitionId("R-1"), ext))
                .sorted()
                .map(row -> row + ",ACQUIRED,,2026-12-18T00:00:00Z,2026-12-18," + group + "\n")
                .collect(Collectors.joining());
        assertThat(file("acquisitions", D)).isEqualTo(
                "HEADER,ACQUISITIONS,A,2026-12-18,PARTIAL\n" + ACQUISITION_COLUMNS + rows + "TRAILER,3,4000\n");
        assertThat(file("acquisitions", D.plusDays(1))).isEqualTo("HEADER,ACQUISITIONS,A,2026-12-19,PARTIAL\n"
                + ACQUISITION_COLUMNS
                + "%s,ACQ-3,PURCHASE,%s,4000,ACQUIRED,,2026-12-19T15:00:00Z,2026-12-19,%s\n"
                        .formatted(externalAcquisitionId("ACQ-3"), late, payoutGroupId("ACQ-3"))
                + "TRAILER,1,4000\n");
    }

    @Test
    void acquisitionsFileIsPartialBeforeCloseAndFinalAfter() throws Exception {
        claim("ACQ-1", "PURCHASE", approve("p1", 1000, AT), null, 1000);
        setClock(businessDays.endOf(D.plusDays(1)));

        String partial = file("acquisitions", D);
        assertThat(partial).startsWith("HEADER,ACQUISITIONS,A,2026-12-18,PARTIAL\n");

        // 그 영업일의 지급 예정 파일을 내보내면 닫힌다
        bytes("payouts", D);

        String closed = file("acquisitions", D);
        assertThat(closed).isEqualTo(partial.replace(",PARTIAL\n", ",FINAL\n"));
        // 닫히지 않은 다음 영업일은 그대로 PARTIAL이고, 닫힌 날 이전은 FINAL이다
        assertThat(file("acquisitions", D.plusDays(1))).startsWith("HEADER,ACQUISITIONS,A,2026-12-19,PARTIAL\n");
        assertThat(file("acquisitions", D.minusDays(1))).startsWith("HEADER,ACQUISITIONS,A,2026-12-17,FINAL\n");
    }

    @Test
    void acquisitionRowsCarryOriginalAndGroupOnlyWhenAcquired() throws Exception {
        String acquired = approve("p1", 1000, AT);
        String rejected = approve("p2", 2000, AT);
        postOk("/admin/acquisition-faults", "{\"requestId\":\"ACQ-2\",\"action\":\"REJECT\"}");
        claim("ACQ-1", "PURCHASE", acquired, null, 1000);
        claim("ACQ-2", "PURCHASE", rejected, null, 2000);
        setClock(businessDays.endOf(D));

        assertThat(file("acquisitions", D)).contains(
                ",ACQ-1,PURCHASE,%s,1000,ACQUIRED,,2026-12-18T00:00:00Z,2026-12-18,%s\n"
                        .formatted(acquired, payoutGroupId("ACQ-1")),
                ",ACQ-2,PURCHASE,%s,2000,REJECTED,TEST_REJECT,2026-12-18T00:00:00Z,2026-12-18,\n"
                        .formatted(rejected));
    }

    @Test
    void transactionsFileIsAlwaysFinal() throws Exception {
        approve("p1", 1000, AT);
        setClock(businessDays.endOf(D));

        String open = file("transactions", D);
        assertThat(open).startsWith("HEADER,TRANSACTIONS,A,2026-12-18,FINAL\n");
        bytes("payouts", D);

        assertThat(file("transactions", D)).isEqualTo(open);
    }

    @Test
    void emptyDayReturnsHeaderAndTrailerOnly() throws Exception {
        setClock(businessDays.endOf(D));

        assertThat(file("transactions", D))
                .isEqualTo("HEADER,TRANSACTIONS,A,2026-12-18,FINAL\n" + TRANSACTION_COLUMNS + "TRAILER,0,0\n");
        assertThat(file("acquisitions", D))
                .isEqualTo("HEADER,ACQUISITIONS,A,2026-12-18,PARTIAL\n" + ACQUISITION_COLUMNS + "TRAILER,0,0\n");
    }

    @Test
    void unfinishedBusinessDateIs409() throws Exception {
        setClock(businessDays.endOf(D).minusNanos(1_000));
        for (String type : new String[] {"transactions", "acquisitions"}) {
            for (LocalDate date : new LocalDate[] {D, D.plusDays(1)}) {
                MvcResult result = export(type, date.toString());
                assertThat(result.getResponse().getStatus()).isEqualTo(409);
                assertThat(result.getResponse().getContentAsString())
                        .isEqualTo("{\"code\":\"BUSINESS_DATE_NOT_ENDED\"}");
            }
        }
        setClock(businessDays.endOf(D));
        assertThat(export("transactions", D.toString()).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void unknownTypeIs404AndInvalidDateIs400() throws Exception {
        setClock(businessDays.endOf(D));

        assertThat(export("unknown", D.toString()).getResponse().getStatus()).isEqualTo(404);
        for (String date : new String[] {"20261218", "2026-13-01", "+10000-01-01", "", "yesterday"}) {
            assertThat(export("transactions", date).getResponse().getStatus()).as(date).isEqualTo(400);
        }
        mockMvc.perform(get("/v1/settlement-files/transactions")).andExpect(status().isBadRequest());
    }

    @Test
    void sameRecordsProduceSameBytes() throws Exception {
        for (int i = 0; i < 5; i++) {
            String ext = approve("s" + i, 100, AT);
            claim("ACQ-s" + i, "PURCHASE", ext, null, 100);
        }
        setClock(businessDays.endOf(D));
        byte[] transactions = bytes("transactions", D);
        byte[] acquisitions = bytes("acquisitions", D);
        setClock(AT.plus(Duration.ofDays(30)));

        assertThat(bytes("transactions", D)).isEqualTo(transactions);
        assertThat(bytes("acquisitions", D)).isEqualTo(acquisitions);
    }

    @Test
    void resendOnLaterDayDoesNotChangeAcquisitionFiles() throws Exception {
        String ext = approve("q1", 1000, AT);
        claim("ACQ-q1", "PURCHASE", ext, null, 1000);
        setClock(businessDays.endOf(D.plusDays(2)));
        byte[] day = bytes("acquisitions", D);
        byte[] later = bytes("acquisitions", D.plusDays(2));

        claim("ACQ-q1", "PURCHASE", ext, null, 1000);

        assertThat(bytes("acquisitions", D)).isEqualTo(day);
        assertThat(bytes("acquisitions", D.plusDays(2))).isEqualTo(later);
    }

    @Test
    void fieldsWithCommaQuoteNewlineAreQuoted() throws Exception {
        // requestId = a,"b<줄바꿈>c
        String ext = approve("a,\\\"b\\nc", 700, AT);
        setClock(businessDays.endOf(D));

        assertThat(file("transactions", D))
                .contains("\nAUTH," + ext + ",\"a,\"\"b\nc\",,700,2026-12-18T00:00:00Z\nTRAILER,1,700\n");
    }
}
