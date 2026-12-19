package com.mockpg;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 원거래별 취소 장애 예약. 예약은 한 번만 소비되며, 테스트 환경에서만 admin API로 채워진다.
 */
@Component
public class CancellationFaults {

    public enum Action {
        DELAY_AFTER_SAVE, REJECT, HOLD, DROP_BEFORE_SAVE
    }

    public record Fault(Action action, long delayMillis) {
    }

    private final ConcurrentHashMap<String, Fault> faults = new ConcurrentHashMap<>();

    public void arm(String originalExtTxId, Fault fault) {
        faults.put(originalExtTxId, fault);
    }

    /** 예약을 원자적으로 꺼낸다. 없으면 null이다. */
    public Fault take(String originalExtTxId) {
        return faults.remove(originalExtTxId);
    }

    public void clear() {
        faults.clear();
    }
}
