package com.mockpg;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * requestId별 매입 장애 예약. 예약은 한 번만 소비되며, 테스트 환경에서만 admin API로 채워진다.
 */
@Component
public class AcquisitionFaults {

    public enum Action {
        DELAY_RESPONSE, DROP, REJECT, DELAY
    }

    /** value는 DELAY_RESPONSE면 밀리초, DELAY면 일수이고 나머지는 쓰지 않는다. */
    public record Fault(Action action, long value) {
    }

    private final ConcurrentHashMap<String, Fault> faults = new ConcurrentHashMap<>();

    public void arm(String requestId, Fault fault) {
        faults.put(requestId, fault);
    }

    /** 예약을 원자적으로 꺼낸다. 없으면 null이다. */
    public Fault take(String requestId) {
        return faults.remove(requestId);
    }

    public void clear() {
        faults.clear();
    }
}
