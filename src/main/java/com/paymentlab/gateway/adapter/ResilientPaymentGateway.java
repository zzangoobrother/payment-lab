package com.paymentlab.gateway.adapter;

import com.paymentlab.gateway.port.AuthorizationRequest;
import com.paymentlab.gateway.port.CancelResult;
import com.paymentlab.gateway.port.CancellationInquiryRequest;
import com.paymentlab.gateway.port.CancellationInquiryResult;
import com.paymentlab.gateway.port.CancellationRequest;
import com.paymentlab.gateway.port.GatewayResult;
import com.paymentlab.gateway.port.InquiryRequest;
import com.paymentlab.gateway.port.InquiryResult;
import com.paymentlab.gateway.port.NotSentReason;
import com.paymentlab.gateway.port.PaymentGateway;
import com.paymentlab.gateway.routing.ProviderCircuits;
import com.paymentlab.shared.Channel;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.util.concurrent.TimeUnit;

/**
 * 승인 호출만 결제사별 Circuit Breaker와 Bulkhead로 보호하는 래퍼. 조회·취소·취소 조회는 그대로 위임하고 집계하지 않는다.
 * 집계: Approved·Declined는 성공, Unknown·NotSent(CONNECT_FAILED)는 실패, 회로·Bulkhead 거절은 집계하지 않는다.
 *
 * <p>매장 몫이 있으면 온라인 승인은 온라인 상한과 전체 한도를 모두 얻어야 나가고, 매장 승인은 전체 한도만 얻는다.
 * <b>온라인 상한을 먼저 얻고 전체 한도를 얻으며, 돌려줄 때는 전체 한도를 먼저 돌려준다.</b>
 * 거꾸로 하면 온라인 상한에 걸릴 요청이 전체 자리를 잠깐 쥐어, 온라인이 실제로 보낸 것은 상한 이하인데도
 * 매장이 거절될 수 있다.
 */
public class ResilientPaymentGateway implements PaymentGateway {

    private static final GatewayResult CIRCUIT_OPEN = new GatewayResult.NotSent(NotSentReason.CIRCUIT_OPEN);
    private static final GatewayResult BULKHEAD_FULL = new GatewayResult.NotSent(NotSentReason.BULKHEAD_FULL);

    private final PaymentGateway delegate;
    private final ProviderCircuits circuits;

    public ResilientPaymentGateway(PaymentGateway delegate, ProviderCircuits circuits) {
        this.delegate = delegate;
        this.circuits = circuits;
    }

    @Override
    public GatewayResult authorize(AuthorizationRequest request) {
        CircuitBreaker circuitBreaker = circuits.circuitBreaker(request.provider());
        Bulkhead total = circuits.bulkhead(request.provider());
        // 매장 승인이거나 매장 몫이 0이면 null이다
        Bulkhead onlineLimit = request.channel() == Channel.ONLINE
                ? circuits.onlineLimit(request.provider()).orElse(null)
                : null;

        // HALF_OPEN 허용 수 소진을 포함한 모든 회로 허가 거절은 집계하지 않는다
        if (!circuitBreaker.tryAcquirePermission()) {
            return CIRCUIT_OPEN;
        }
        // 순서를 지킨다: 온라인 상한 → 전체 한도(클래스 설명 참고)
        if (onlineLimit != null && !onlineLimit.tryAcquirePermission()) {
            return notAcquired(circuitBreaker);
        }
        if (!total.tryAcquirePermission()) {
            // 호출에 쓰지 않은 자리라 완료가 아니라 반납이다
            if (onlineLimit != null) {
                onlineLimit.releasePermission();
            }
            return notAcquired(circuitBreaker);
        }

        long start = System.nanoTime();
        GatewayResult result;
        try {
            result = delegate.authorize(request);
        } catch (Throwable e) {
            circuitBreaker.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, e);
            throw e;
        } finally {
            // 얻은 순서의 거꾸로: 전체 한도 → 온라인 상한
            total.onComplete();
            if (onlineLimit != null) {
                onlineLimit.onComplete();
            }
        }
        record(circuitBreaker, result, System.nanoTime() - start);
        return result;
    }

    /** 온라인 상한이나 전체 한도를 얻지 못해 보내지 않은 경우. 어느 한도에서 막혔든 처리는 같다. */
    private static GatewayResult notAcquired(CircuitBreaker circuitBreaker) {
        // 호출하지 않았으므로 회로 허가를 돌려줘 HALF_OPEN 허용 수가 새지 않게 한다
        circuitBreaker.releasePermission();
        // 인터럽트로 얻지 못한 것은 포화가 아니다. 플래그를 둔 채 전파해 기존 예외 경로(복구 조회)로 넘긴다
        if (Thread.currentThread().isInterrupted()) {
            throw new ProviderCallInterruptedException();
        }
        return BULKHEAD_FULL;
    }

    private static void record(CircuitBreaker circuitBreaker, GatewayResult result, long durationNanos) {
        switch (result) {
            case GatewayResult.Approved approved -> circuitBreaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
            case GatewayResult.Declined declined -> circuitBreaker.onSuccess(durationNanos, TimeUnit.NANOSECONDS);
            case GatewayResult.Unknown unknown -> circuitBreaker.onError(durationNanos, TimeUnit.NANOSECONDS,
                    new ProviderCallFailure("UNKNOWN"));
            case GatewayResult.NotSent notSent -> {
                if (notSent.reason() == NotSentReason.CONNECT_FAILED) {
                    circuitBreaker.onError(durationNanos, TimeUnit.NANOSECONDS,
                            new ProviderCallFailure("CONNECT_FAILED"));
                } else {
                    // 위임 대상이 이미 회로·Bulkhead 거절을 돌려준 경우: 호출하지 않았으니 허가만 돌려준다
                    circuitBreaker.releasePermission();
                }
            }
        }
    }

    @Override
    public InquiryResult inquire(InquiryRequest request) {
        return delegate.inquire(request);
    }

    @Override
    public CancelResult cancel(CancellationRequest request) {
        return delegate.cancel(request);
    }

    @Override
    public CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request) {
        return delegate.inquireCancellation(request);
    }

    /** 집계용 실패 표식. 스택을 채우지 않고 사유 분류만 담는다. */
    private static final class ProviderCallFailure extends RuntimeException {
        ProviderCallFailure(String kind) {
            super(kind, null, false, false);
        }
    }
}
