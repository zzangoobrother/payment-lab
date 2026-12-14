package com.mockpg;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 승인 결과와 순번, 통계를 메모리에 보관한다. requestId 단위로 멱등하다. */
@Component
public class AuthorizationStore {

    public record Result(String requestId, String status, String extTxId, String declineCode) {
    }

    private record Entry(long amount, Result result) {
    }

    /** 같은 requestId에 다른 금액이 들어왔을 때 던진다. */
    public static class RequestIdConflictException extends RuntimeException {
        public RequestIdConflictException(String requestId) {
            super("requestId 충돌: " + requestId);
        }
    }

    private final String providerId;
    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong authorizeCalls = new AtomicLong();

    public AuthorizationStore(@Value("${mockpg.provider-id:A}") String providerId) {
        this.providerId = providerId;
    }

    /** 이미 처리한 requestId면 저장된 결과를 반환하고, 아니면 새로 판정해 저장한다. */
    public Result authorize(String requestId, long amount, String authToken) {
        authorizeCalls.incrementAndGet();
        Entry entry = entries.computeIfAbsent(requestId, id -> new Entry(amount, decide(id, authToken)));
        if (entry.amount() != amount) {
            throw new RequestIdConflictException(requestId);
        }
        return entry.result();
    }

    // computeIfAbsent 안에서만 호출되므로 requestId당 최대 1회 실행되어 순번이 중복 소모되지 않는다
    private Result decide(String requestId, String authToken) {
        if ("mock-decline".equals(authToken)) {
            return new Result(requestId, "DECLINED", null, "CARD_DECLINED");
        }
        String extTxId = "%s-%06d".formatted(providerId, sequence.incrementAndGet());
        return new Result(requestId, "APPROVED", extTxId, null);
    }

    public long authorizeCalls() {
        return authorizeCalls.get();
    }

    public long approvedCount() {
        return entries.values().stream().filter(e -> "APPROVED".equals(e.result().status())).count();
    }

    public void reset() {
        entries.clear();
        sequence.set(0);
        authorizeCalls.set(0);
    }
}
