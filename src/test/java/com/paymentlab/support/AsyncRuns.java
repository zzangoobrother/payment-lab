package com.paymentlab.support;

import com.paymentlab.settlement.application.SettlementAsyncExecutor;
import java.util.concurrent.TimeUnit;

/** 비동기 실행 테스트의 도우미. */
public final class AsyncRuns {

    private AsyncRuns() {
    }

    /**
     * 실행기에 남은 작업이 없어질 때까지 기다린다(상한 5초). 여유 전부를 한 번에 잡을 수 있으면 남은 작업이 없다.
     * 어딘가에서 여유가 새면 여기서 실패한다. 남은 작업이 다음 테스트의 DB를 건드리지 않게 테스트 끝에서 부른다.
     */
    public static void awaitIdle(SettlementAsyncExecutor executor, int threads) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int reserved = 0;
        while (reserved < threads) {
            if (executor.tryReserve()) {
                reserved++;
            } else if (System.nanoTime() > deadline) {
                release(executor, reserved);
                throw new AssertionError("5초 안에 비동기 실행기가 비지 않았다. 남은 여유: " + reserved + "/" + threads);
            } else {
                Thread.sleep(20);
            }
        }
        release(executor, reserved);
    }

    private static void release(SettlementAsyncExecutor executor, int reserved) {
        for (int i = 0; i < reserved; i++) {
            executor.release();
        }
    }
}
