package com.paymentlab.payment.application;

import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.payment.domain.NotSentReason;
import com.paymentlab.shared.Channel;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 결제 시도의 지표를 쓴다(설계 5.2~5.4). 쓰기만 하고 예외를 잡지 않는다.
 * 운영 코드는 {@link AttemptMetrics}만 부른다. 쓰기 메서드가 public인 것은 다른 패키지의 통합 테스트가 스파이로 막기 때문이다.
 */
@Component
public class AttemptMeters {

    public enum Operation { AUTHORIZE, CANCEL, COMPENSATION_CANCEL }

    public enum Phase { INITIAL, RECOVERY }

    public enum Result { APPROVED, DECLINED, UNKNOWN, NOT_SENT }

    private static final String RESULTS = "payment.attempt.results";
    private static final String RECOVERY_DURATION = "payment.recovery.duration";
    private static final String CALL = "payment.attempt.call";

    /** NOT_SENT가 아닌 결과의 reason 태그. */
    private static final String NO_REASON = "NONE";

    /** 설계 5.3의 히스토그램 경계. */
    private static final Duration[] RECOVERY_BOUNDARIES = {
            Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(5),
            Duration.ofMinutes(10), Duration.ofMinutes(30), Duration.ofHours(1)};

    private final MeterRegistry registry;

    @Autowired
    public AttemptMeters(MeterRegistry registry, ProviderCircuits circuits) {
        this(registry, circuits.providers());
    }

    AttemptMeters(MeterRegistry registry, Set<String> providers) {
        this.registry = registry;
        registerZero(providers);
    }

    /** reason이 null이면 태그는 NONE. */
    public void countResult(String provider, Channel channel, Operation operation, Phase phase, Result result,
            NotSentReason reason) {
        counter(provider, channel, operation, phase, result, reason).increment();
    }

    public void recordRecovery(String provider, Operation operation, Duration elapsed) {
        recoveryTimer(provider, operation).record(atLeastZero(elapsed));
    }

    public void recordCall(String provider, Channel channel, Operation operation, Duration elapsed) {
        callTimer(provider, channel, operation).record(atLeastZero(elapsed));
    }

    /**
     * 나올 수 있는 카운터와 타이머의 태그 조합을 0으로 만들어 둔다. 0이 먼저 수집되지 않으면 처음 생긴 사건이
     * 한 수집 간격에 몰릴 때 {@code increase}·{@code rate}가 그 증가를 보지 못한다. 첫 수집보다 먼저 끝난 사건은
     * 이렇게 해도 보이지 않는다.
     */
    private void registerZero(Set<String> providers) {
        for (String provider : providers) {
            for (Operation operation : Operation.values()) {
                recoveryTimer(provider, operation);
            }
            for (Channel channel : Channel.values()) {
                // 보상 취소는 호출 타이머로 재지 않는다(설계 5.4)
                for (Operation operation : List.of(Operation.AUTHORIZE, Operation.CANCEL)) {
                    callTimer(provider, channel, operation);
                }
                for (Operation operation : Operation.values()) {
                    for (Phase phase : Phase.values()) {
                        for (Result result : Result.values()) {
                            for (NotSentReason reason : reasons(operation, phase, result)) {
                                counter(provider, channel, operation, phase, result, reason);
                            }
                        }
                    }
                }
            }
        }
    }

    private Timer recoveryTimer(String provider, Operation operation) {
        return Timer.builder(RECOVERY_DURATION)
                .tags("provider", provider, "operation", operation.name())
                .serviceLevelObjectives(RECOVERY_BOUNDARIES)
                .register(registry);
    }

    private Timer callTimer(String provider, Channel channel, Operation operation) {
        return Timer.builder(CALL)
                .tags("provider", provider, "channel", channel.name(), "operation", operation.name())
                .register(registry);
    }

    /** 설계 5.2의 조합 표. 빈 목록이면 나올 수 없는 조합이고, null 하나는 사유 없음이다. */
    private static List<NotSentReason> reasons(Operation operation, Phase phase, Result result) {
        List<NotSentReason> none = Collections.singletonList(null);
        return switch (result) {
            case APPROVED, DECLINED -> none;
            case UNKNOWN -> phase == Phase.INITIAL ? none : List.of();
            case NOT_SENT -> {
                if (phase == Phase.RECOVERY) {
                    yield List.of(NotSentReason.CONFIRMED_NOT_PROCESSED);
                }
                // 취소는 라우팅 사유로 미전송이 되지 않는다
                yield operation == Operation.AUTHORIZE
                        ? List.of(NotSentReason.CONNECT_FAILED, NotSentReason.CIRCUIT_OPEN,
                                NotSentReason.BULKHEAD_FULL)
                        : List.of();
            }
        };
    }

    private Counter counter(String provider, Channel channel, Operation operation, Phase phase, Result result,
            NotSentReason reason) {
        return Counter.builder(RESULTS)
                .tags("provider", provider, "channel", channel.name(), "operation", operation.name(),
                        "phase", phase.name(), "result", result.name(),
                        "reason", reason == null ? NO_REASON : reason.name())
                .register(registry);
    }

    /** 타이머는 음수 시간을 버리므로 0으로 올린다(시계가 뒤로 간 경우에도 건수는 남긴다). */
    private static Duration atLeastZero(Duration elapsed) {
        return elapsed.isNegative() ? Duration.ZERO : elapsed;
    }
}
