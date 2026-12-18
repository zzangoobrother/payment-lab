package com.mockpg;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;

/** Mock의 현재 시각. 기본은 시스템 시계(UTC)이고, admin API로 고정할 수 있다. */
@Component
public class MockClock {

    private final AtomicReference<Instant> fixed = new AtomicReference<>();

    public Instant now() {
        Instant pinned = fixed.get();
        return pinned != null ? pinned : Instant.now();
    }

    public void fix(Instant instant) {
        fixed.set(instant);
    }

    public void clear() {
        fixed.set(null);
    }
}
