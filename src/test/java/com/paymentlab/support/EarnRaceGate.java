package com.paymentlab.support;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockingDetails;

import com.paymentlab.point.infrastructure.PointLotRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 적립 동시 요청을 실제로 겹치게 만드는 테스트 도우미. 처음 두 번의 earn_ref 조회를 조회 직후에 서로
 * 기다리게 해, 두 트랜잭션이 모두 "Lot 없음"을 본 상태로 다음 단계에 들어간다.
 */
public final class EarnRaceGate {

    private EarnRaceGate() {
    }

    /** MockitoSpyBean으로 감싼 저장소에 걸고, earn_ref 조회 횟수를 세는 카운터를 돌려준다. */
    public static AtomicInteger arm(PointLotRepository spiedLots) {
        // 저장소 프록시의 스파이는 실제 객체에 위임하는 기본 응답을 쓰므로 callRealMethod를 부를 수 없다
        var delegate = mockingDetails(spiedLots).getMockCreationSettings().getDefaultAnswer();
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger lookups = new AtomicInteger();
        doAnswer(invocation -> {
            Object found = delegate.answer(invocation);
            if (lookups.incrementAndGet() <= 2) {
                barrier.await(5, TimeUnit.SECONDS);
            }
            return found;
        }).when(spiedLots).findByEarnRef(anyString());
        return lookups;
    }

    /** 두 작업을 동시에 실행해 결과를 순서대로 돌려준다. */
    public static <T> List<T> together(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<T> results = new ArrayList<>();
            for (Future<T> future : executor.invokeAll(List.of(first, second), 30, TimeUnit.SECONDS)) {
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }
}
