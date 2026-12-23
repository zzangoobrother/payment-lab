package com.paymentlab.settlement.application;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 실행 한 번의 처리 건수. 스레드에 안전하며 키는 처음 올린 순서를 유지한다. */
public final class RunCounters {

    private final Map<String, Long> counts = new LinkedHashMap<>();

    public synchronized void add(String key, long n) {
        counts.merge(key, n, Long::sum);
    }

    /** 호출 시점의 건수. 이후의 add는 반영되지 않는다. */
    public synchronized Map<String, Long> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(counts));
    }
}
