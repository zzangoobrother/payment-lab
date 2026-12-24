package com.mockpg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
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
class AcquisitionFaultTest extends MockDatabaseTest {

    /** 2026-12-18 09:00 KST */
    private static final Instant AT = Instant.parse("2026-12-18T00:00:00Z");
    private static final LocalDate D = LocalDate.parse("2026-12-18");

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    MockBusinessDays businessDays;

    private ExecutorService executor;

    @BeforeEach
    void reset() throws Exception {
        executor = Executors.newSingleThreadExecutor();
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNoContent());
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        setClock(AT);
    }

    @AfterEach
    void shutdown() {
        executor.shutdownNow();
    }

    private void setClock(Instant instant) throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"%s\"}".formatted(instant))).andExpect(status().isNoContent());
    }

    private String approve(String requestId) throws Exception {
        mockMvc.perform(post("/v1/authorizations").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","amount":1000,"authToken":"tok","requestedAt":"%s"}
                        """.formatted(requestId, AT))).andExpect(status().isOk());
        return jdbcTemplate.queryForObject(
                "SELECT ext_tx_id FROM mock_authorization WHERE request_id = ?", String.class, requestId);
    }

    private int armStatus(String body) throws Exception {
        return mockMvc.perform(post("/admin/acquisition-faults").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andReturn().getResponse().getStatus();
    }

    private void fault(String requestId, String action, Long value) throws Exception {
        assertThat(armStatus("{\"requestId\":\"%s\",\"action\":\"%s\",\"value\":%s}"
                .formatted(requestId, action, value))).isEqualTo(204);
    }

    private MvcResult purchase(String requestId, String original) throws Exception {
        return mockMvc.perform(post("/v1/acquisitions").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"requestId":"%s","kind":"PURCHASE","originalExtTxId":"%s","amount":1000,\
                        "merchantId":"M001","businessDate":"%s"}
                        """.formatted(requestId, original, D))).andReturn();
    }

    private static void assertAccepted(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString()).contains("\"status\":\"ACCEPTED\"");
    }

    private String file(LocalDate date) throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/settlement-files/acquisitions")
                .param("businessDate", date.toString())).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return result.getResponse().getContentAsString();
    }

    private String payoutGroupId(String requestId) {
        return jdbcTemplate.queryForObject("SELECT payout_group_id FROM mock_acquisition WHERE request_id = ?",
                String.class, requestId);
    }

    private String resultStatus(String requestId) {
        return jdbcTemplate.query("SELECT result_status FROM mock_acquisition WHERE request_id = ?",
                (rs, i) -> rs.getString(1), requestId).stream().findFirst().orElse(null);
    }

    @Test
    void dropFaultAcceptsButEmitsNoResult() throws Exception {
        String ext = approve("f1");
        fault("ACQ-1", "DROP", null);

        assertAccepted(purchase("ACQ-1", ext));

        assertThat(resultStatus("ACQ-1")).isEqualTo("NONE");
        setClock(businessDays.endOf(D));
        assertThat(file(D)).doesNotContain("ACQ-1").endsWith("TRAILER,0,0\n");
    }

    @Test
    void rejectFaultEmitsRejectedResult() throws Exception {
        String ext = approve("f2");
        fault("ACQ-2", "REJECT", null);

        assertAccepted(purchase("ACQ-2", ext));

        setClock(businessDays.endOf(D));
        assertThat(file(D))
                .contains(",ACQ-2,PURCHASE,%s,1000,REJECTED,TEST_REJECT,2026-12-18T00:00:00Z,2026-12-18,\n".formatted(ext),
                        "TRAILER,1,1000\n");
    }

    @Test
    void delayFaultMovesAcquisitionDate() throws Exception {
        String ext = approve("f3");
        fault("ACQ-3", "DELAY", 2L);

        MvcResult result = purchase("ACQ-3", ext);

        assertAccepted(result);
        assertThat(result.getResponse().getContentAsString()).contains("\"acquisitionDate\":\"2026-12-20\"");
        setClock(businessDays.endOf(D.plusDays(2)));
        assertThat(file(D)).endsWith("TRAILER,0,0\n");
        assertThat(file(D.plusDays(2)))
                .contains(",ACQ-3,PURCHASE,%s,1000,ACQUIRED,,2026-12-18T00:00:00Z,2026-12-20,%s\n"
                        .formatted(ext, payoutGroupId("ACQ-3")));
        // 재전송은 처음 정한 매입 영업일 그대로다
        assertThat(purchase("ACQ-3", ext).getResponse().getContentAsString())
                .isEqualTo(result.getResponse().getContentAsString());
    }

    @Test
    void delayResponseCommitsBeforeResponding() throws Exception {
        String ext = approve("f4");
        fault("ACQ-4", "DELAY_RESPONSE", 1500L);

        long start = System.nanoTime();
        Future<MvcResult> future = executor.submit(() -> purchase("ACQ-4", ext));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (resultStatus("ACQ-4") == null && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        // 응답은 아직 지연 중이지만 행은 이미 커밋돼 있다
        assertThat(resultStatus("ACQ-4")).isEqualTo("ACQUIRED");
        assertThat(future.isDone()).isFalse();

        assertAccepted(future.get(10, TimeUnit.SECONDS));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(1500));
    }

    @Test
    void faultAppliesOnlyToFirstAcceptanceOfThatRequestId() throws Exception {
        String ext = approve("f5");
        String other = approve("f6");
        assertAccepted(purchase("ACQ-5", ext));
        // 이미 접수한 requestId에 예약해도 재전송은 기록을 바꾸지 않는다
        fault("ACQ-5", "DROP", null);
        assertAccepted(purchase("ACQ-5", ext));
        assertThat(resultStatus("ACQ-5")).isEqualTo("ACQUIRED");
        // 다른 requestId의 예약은 영향이 없다
        assertAccepted(purchase("ACQ-6", other));
        assertThat(resultStatus("ACQ-6")).isEqualTo("ACQUIRED");
    }

    @Test
    void resetClearsArmedFaults() throws Exception {
        fault("ACQ-7", "DROP", null);
        mockMvc.perform(post("/admin/reset")).andExpect(status().isNoContent());
        String ext = approve("f7");

        assertAccepted(purchase("ACQ-7", ext));

        assertThat(resultStatus("ACQ-7")).isEqualTo("ACQUIRED");
    }

    @Test
    void faultArmingValidatesInput() throws Exception {
        List<String> invalid = List.of(
                "{\"action\":\"DROP\"}",
                "{\"requestId\":\" \",\"action\":\"DROP\"}",
                "{\"requestId\":\"%s\",\"action\":\"DROP\"}".formatted("a".repeat(65)),
                "{\"requestId\":\"x\"}",
                "{\"requestId\":\"x\",\"action\":\"HOLD\"}",
                "{\"requestId\":\"x\",\"action\":\"DELAY_RESPONSE\"}",
                "{\"requestId\":\"x\",\"action\":\"DELAY_RESPONSE\",\"value\":-1}",
                "{\"requestId\":\"x\",\"action\":\"DELAY_RESPONSE\",\"value\":60001}",
                "{\"requestId\":\"x\",\"action\":\"DELAY\"}",
                "{\"requestId\":\"x\",\"action\":\"DELAY\",\"value\":0}",
                "{\"requestId\":\"x\",\"action\":\"DELAY\",\"value\":31}");
        for (String body : invalid) {
            assertThat(armStatus(body)).as(body).isEqualTo(400);
        }
        // 경계값과 value 없는 DROP·REJECT는 통과한다
        fault("x", "DELAY_RESPONSE", 0L);
        fault("x", "DELAY_RESPONSE", 60_000L);
        fault("x", "DELAY", 1L);
        fault("x", "DELAY", 30L);
        assertThat(armStatus("{\"requestId\":\"x\",\"action\":\"DROP\"}")).isEqualTo(204);
        assertThat(armStatus("{\"requestId\":\"x\",\"action\":\"REJECT\"}")).isEqualTo(204);
    }
}
