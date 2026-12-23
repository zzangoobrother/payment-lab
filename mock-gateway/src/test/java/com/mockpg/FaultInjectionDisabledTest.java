package com.mockpg;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** 기본 설정(mockpg.admin.fault-injection-enabled=false)에서는 장애 주입 엔드포인트가 없다. */
class FaultInjectionDisabledTest extends MockDatabaseTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void faultEndpointsAreNotFoundByDefault() throws Exception {
        mockMvc.perform(post("/admin/cancellation-faults").contentType(MediaType.APPLICATION_JSON)
                .content("{\"originalExtTxId\":\"A-x\",\"action\":\"REJECT\",\"delayMillis\":0}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/admin/cancellation-faults/release").contentType(MediaType.APPLICATION_JSON)
                .content("{\"cancelRequestId\":\"c\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void faultApiIsAbsentWhenDisabled() throws Exception {
        mockMvc.perform(post("/admin/acquisition-faults").contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"ACQ-x\",\"action\":\"DROP\"}"))
                .andExpect(status().isNotFound());
    }
}
