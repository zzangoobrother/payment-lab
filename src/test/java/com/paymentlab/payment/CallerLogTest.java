package com.paymentlab.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.payment.application.Caller;
import com.paymentlab.payment.application.CancelCommand;
import com.paymentlab.payment.application.CancelOutcome;
import com.paymentlab.payment.application.CancelResultKind;
import com.paymentlab.payment.application.CancelService;
import com.paymentlab.payment.application.PayCommand;
import com.paymentlab.payment.application.PayOutcome;
import com.paymentlab.payment.application.PaymentQuery;
import com.paymentlab.payment.application.PaymentService;
import com.paymentlab.payment.domain.LegSpec;
import com.paymentlab.payment.domain.PaymentException;
import com.paymentlab.payment.domain.PaymentMethod;
import com.paymentlab.payment.domain.PaymentStatus;
import com.paymentlab.shared.Channel;
import com.paymentlab.shared.money.Money;
import com.paymentlab.support.IntegrationTest;
import com.paymentlab.support.TestCallers;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 소유권 거부와 POS 단말 요청의 로그(설계 5.7, 6의 O-9, O-14). */
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class CallerLogTest extends IntegrationTest {

    private static final Caller A = TestCallers.MEMBER;
    private static final Caller B = TestCallers.member(2);
    private static final Caller T1 = TestCallers.terminal("T-01");
    private static final Caller T2 = TestCallers.terminal("T-02");
    private static final Caller T3 = TestCallers.terminal("T-03");

    private static final long AMOUNT = 80_000;
    private static final String DENIED = "소유권 거부";
    private static final String POS_REQUEST = "POS 요청";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    PaymentService paymentService;

    @Autowired
    CancelService cancelService;

    @Autowired
    PaymentQuery paymentQuery;

    @MockitoSpyBean
    PaymentGateway gateway;

    private static PayCommand payCommand(Caller caller, String key, String orderRef, Channel channel) {
        return new PayCommand(caller, key, orderRef, channel,
                List.of(new LegSpec(PaymentMethod.CARD, Money.won(AMOUNT))), "mock-approve");
    }

    private long paid(Caller caller, String orderRef, Channel channel) {
        testOrders.create(orderRef, channel, AMOUNT);
        PayOutcome outcome = paymentService.pay(payCommand(caller, "K-" + orderRef, orderRef, channel));
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PAID);
        return outcome.view().paymentId();
    }

    private CancelOutcome cancel(Caller caller, String key, long paymentId) {
        return cancelService.cancel(new CancelCommand(caller, key, paymentId));
    }

    /** 표식이 든 로그 줄에서 메시지 부분만 뽑는다. 로그 수준도 함께 확인한다. */
    private static List<String> messages(CapturedOutput output, String marker, String level) {
        return output.getAll().lines()
                .filter(line -> line.contains(marker))
                .peek(line -> assertThat(line).contains(" " + level + " "))
                .map(line -> line.substring(line.indexOf(marker)))
                .toList();
    }

    private static List<String> denials(CapturedOutput output) {
        return messages(output, DENIED, "WARN");
    }

    private static List<String> posRequests(CapturedOutput output) {
        return messages(output, POS_REQUEST, "INFO");
    }

    private static String denial(String operation, String caller, Long targetId) {
        return "소유권 거부: operation=" + operation + ", caller=" + caller + ", targetId=" + targetId;
    }

    private static String posLog(String operation, long paymentId, String terminalId, boolean started) {
        return "POS 요청: operation=" + operation + ", paymentId=" + paymentId + ", terminalId=" + terminalId
                + ", started=" + started;
    }

    private String authorizationExtTxId(long paymentId) {
        return jdbcTemplate.queryForObject("""
                SELECT a.ext_tx_id FROM payment_attempt a JOIN payment_leg l ON l.id = a.leg_id
                WHERE l.payment_id = ? AND a.operation = 'AUTHORIZE'""", String.class, paymentId);
    }

    @Test
    void denialIsLoggedWithTarget(CapturedOutput output) {
        long paymentId = paid(A, "O-LOG", Channel.ONLINE);
        long orderId = testOrders.create("O-LOG-2", Channel.ONLINE, AMOUNT).id();

        assertThatThrownBy(() -> paymentService.pay(payCommand(B, "k-1", "O-LOG-2", Channel.ONLINE)))
                .isInstanceOf(PaymentException.class);
        assertThatThrownBy(() -> paymentQuery.viewOwnedBy(B, paymentId)).isInstanceOf(PaymentException.class);
        assertThatThrownBy(() -> cancel(B, "c-1", paymentId)).isInstanceOf(PaymentException.class);

        assertThat(denials(output)).containsExactly(
                denial("PAY", "MEMBER:2", orderId),
                denial("GET", "MEMBER:2", paymentId),
                denial("CANCEL", "MEMBER:2", paymentId));
    }

    @Test
    void missingTargetIsNotLogged(CapturedOutput output) {
        assertThatThrownBy(() -> paymentService.pay(payCommand(A, "k-1", "O-NONE", Channel.ONLINE)))
                .isInstanceOf(PaymentException.class);
        assertThatThrownBy(() -> paymentQuery.viewOwnedBy(A, 999_999L)).isInstanceOf(PaymentException.class);
        assertThatThrownBy(() -> cancel(A, "c-1", 999_999L)).isInstanceOf(PaymentException.class);

        assertThat(output.getAll()).doesNotContain(DENIED);
    }

    @Test
    void channelMismatchIsLoggedWithoutTarget(CapturedOutput output) {
        testOrders.create("O-LOG", Channel.POS, AMOUNT);

        assertThatThrownBy(() -> paymentService.pay(payCommand(A, "k-1", "O-LOG", Channel.POS)))
                .isInstanceOf(PaymentException.class);

        assertThat(denials(output)).containsExactly(denial("PAY", "MEMBER:1", null));
    }

    @Test
    void posRequestsRecordTerminalAndStarter(CapturedOutput output) {
        long paymentId = paid(T1, "O-LOG", Channel.POS);

        cancel(T2, "C-1", paymentId);
        cancel(T1, "C-1", paymentId);
        cancel(T3, "C-2", paymentId);

        assertThat(posRequests(output)).containsExactly(
                posLog("PAY", paymentId, "T-01", true),
                posLog("CANCEL", paymentId, "T-02", true),
                posLog("CANCEL", paymentId, "T-01", false),
                posLog("CANCEL", paymentId, "T-03", false));
    }

    @Test
    void replayedPosPayIsLoggedAsNotStarted(CapturedOutput output) {
        long paymentId = paid(T1, "O-LOG", Channel.POS);

        // 다른 단말이 같은 키로 같은 결제를 다시 보낸다
        PayOutcome replayed = paymentService.pay(payCommand(T2, "K-O-LOG", "O-LOG", Channel.POS));

        assertThat(replayed.view().paymentId()).isEqualTo(paymentId);
        assertThat(posRequests(output)).containsExactly(
                posLog("PAY", paymentId, "T-01", true),
                posLog("PAY", paymentId, "T-02", false));
    }

    @Test
    void posPayIsLoggedBeforeProviderCall(CapturedOutput output) {
        testOrders.create("O-LOG", Channel.POS, AMOUNT);
        AtomicReference<String> atCall = new AtomicReference<>();
        doAnswer(invocation -> {
            atCall.set(output.getAll());
            throw new IllegalStateException("결제사 호출 실패");
        }).when(gateway).authorize(any());

        PayOutcome outcome = paymentService.pay(payCommand(T1, "k-1", "O-LOG", Channel.POS));

        assertThat(atCall.get()).contains(posLog("PAY", outcome.view().paymentId(), "T-01", true));
        assertThat(outcome.view().status()).isEqualTo(PaymentStatus.PROCESSING);
    }

    @Test
    void posCancelIsLoggedBeforeProviderCall(CapturedOutput output) {
        long paymentId = paid(T1, "O-LOG", Channel.POS);
        AtomicReference<String> atCall = new AtomicReference<>();
        doAnswer(invocation -> {
            atCall.set(output.getAll());
            throw new IllegalStateException("결제사 호출 실패");
        }).when(gateway).cancel(any());

        CancelOutcome outcome = cancel(T2, "c-1", paymentId);

        assertThat(atCall.get()).contains(posLog("CANCEL", paymentId, "T-02", true));
        assertThat(outcome.kind()).isEqualTo(CancelResultKind.IN_PROGRESS);
    }

    @Test
    void rejectedPosCancelIsLogged(CapturedOutput output) {
        long paymentId = paid(T1, "O-LOG", Channel.POS);
        mockGateway.armCancellationFault(authorizationExtTxId(paymentId), "REJECT", 0);

        CancelOutcome outcome = cancel(T2, "c-1", paymentId);

        assertThat(outcome.kind()).isEqualTo(CancelResultKind.REJECTED);
        assertThat(posRequests(output)).contains(posLog("CANCEL", paymentId, "T-02", true));
    }

    @Test
    void memberRequestsAreNotLoggedAsPos(CapturedOutput output) {
        long paymentId = paid(A, "O-LOG", Channel.ONLINE);

        assertThat(cancel(A, "c-1", paymentId).kind()).isEqualTo(CancelResultKind.CANCELED);

        assertThat(output.getAll()).doesNotContain(POS_REQUEST);
    }

    private String send(MockHttpServletRequestBuilder request, Caller caller, int expectedStatus) throws Exception {
        var response = mockMvc.perform(request.with(TestCallers.as(caller))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(expectedStatus);
        return body;
    }

    private static MockHttpServletRequestBuilder payRequest(String key, String orderRef, String channel) {
        return post("/v1/payments").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content("{\"orderRef\":\"" + orderRef + "\",\"channel\":\"" + channel
                        + "\",\"legs\":[{\"method\":\"CARD\",\"amount\":80000}],\"authToken\":\"mock-approve\"}");
    }

    private static MockHttpServletRequestBuilder cancelRequest(String key, long paymentId) {
        return post("/v1/payments/" + paymentId + "/cancel").header("Idempotency-Key", key);
    }

    @Test
    void logsDoNotContainSecretsOrRawInput(CapturedOutput output) throws Exception {
        String onlineRef = "REF-SENSITIVE-ONLINE";
        String posRef = "REF-SENSITIVE-POS";
        String missingRef = "REF-SENSITIVE-NONE";
        String payKey = "IDEM-SENSITIVE-PAY";
        String cancelKey = "IDEM-SENSITIVE-CANCEL";
        testOrders.create(onlineRef, Channel.ONLINE, AMOUNT);
        testOrders.create(posRef, Channel.POS, AMOUNT);
        long online = JsonPath.<Number>read(send(payRequest(payKey, onlineRef, "ONLINE"), A, 201), "$.paymentId")
                .longValue();
        long pos = JsonPath.<Number>read(send(payRequest(payKey, posRef, "POS"), T1, 201), "$.paymentId")
                .longValue();

        send(payRequest(payKey, onlineRef, "ONLINE"), B, 404);
        send(payRequest(payKey, missingRef, "ONLINE"), A, 404);
        send(payRequest(payKey, posRef, "POS"), A, 404);
        send(get("/v1/payments/" + online), B, 404);
        send(cancelRequest(cancelKey, online), B, 404);
        send(cancelRequest(cancelKey, pos), T2, 200);
        send(cancelRequest(cancelKey, pos), T1, 200);

        // 검사할 로그가 실제로 남은 상태인지 먼저 확인한다
        assertThat(denials(output)).hasSize(4);
        assertThat(posRequests(output)).hasSize(3);
        assertThat(output.getAll())
                .doesNotContain(ONLINE_TOKEN, POS_TOKEN)
                .doesNotContain(onlineRef, posRef, missingRef)
                .doesNotContain(payKey, cancelKey);
    }
}
