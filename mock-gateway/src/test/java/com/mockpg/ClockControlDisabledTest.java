package com.mockpg;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** 기본 설정(mockpg.admin.clock-control-enabled=false)에서는 시계 조정 엔드포인트가 없다. */
class ClockControlDisabledTest extends MockDatabaseTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void clockControlIsDisabledByDefault() throws Exception {
        mockMvc.perform(put("/admin/clock").contentType(MediaType.APPLICATION_JSON)
                .content("{\"instant\":\"2026-12-18T00:00:00Z\"}")).andExpect(status().isNotFound());
        mockMvc.perform(delete("/admin/clock")).andExpect(status().isNotFound());
    }
}
