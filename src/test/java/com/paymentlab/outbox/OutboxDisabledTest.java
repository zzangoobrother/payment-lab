package com.paymentlab.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paymentlab.outbox.application.OutboxSender;
import com.paymentlab.outbox.worker.OutboxScheduler;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

/** O-16: 주소를 설정하지 않은 기본 컨텍스트는 전송하지 않지만 등록된 주문의 이벤트는 저장한다. */
@AutoConfigureMockMvc
class OutboxDisabledTest extends IntegrationTest {

    @Autowired
    ApplicationContext context;
    @Autowired
    MockMvc mockMvc;
    @Autowired
    PaymentService paymentService;

    @Test
    void eventsAreStoredWithoutSender() {
        assertThat(context.getBeanNamesForType(OutboxScheduler.class)).isEmpty();
        assertThat(context.getBeanNamesForType(OutboxSender.class)).isEmpty();
        testOrders.register(testOrders.create("O-1600", Channel.ONLINE, 10_000));

        paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-1600", "O-1600", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(10_000))), "mock-approve"));

        assertThat(jdbcTemplate.queryForList("SELECT state FROM outbox_event", String.class))
                .containsExactly("PENDING");
    }

    /** 전송을 켜지 않아도 재전송 API는 있다. */
    @Test
    void retryApiExistsWithoutSender() throws Exception {
        testOrders.register(testOrders.create("O-1601", Channel.ONLINE, 10_000));
        paymentService.pay(new PayCommand(TestCallers.MEMBER, "K-1601", "O-1601", Channel.ONLINE,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(10_000))), "mock-approve"));
        jdbcTemplate.update("UPDATE outbox_event SET state = 'PARKED'");
        long id = jdbcTemplate.queryForObject("SELECT id FROM outbox_event", Long.class);

        mockMvc.perform(post("/v1/ops/outbox-events/" + id + "/retry")
                        .header("X-Ops-Token", OPS_TOKEN).header("X-Operator-Id", "op-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("PENDING"));
    }
}
