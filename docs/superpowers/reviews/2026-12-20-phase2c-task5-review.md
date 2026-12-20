# Phase 2c Task 5 코드 리뷰 — 결제사별 Circuit Breaker와 Bulkhead

2026-12-20 · 9640a78 · High 0건, Medium 1건, Low 2건

## Claude Code 작업 요청

[Task 5](../plans/2026-12-20-phase2c-routing.md#L238)와 [설계 §5.5](../specs/2026-12-20-phase2c-routing-design.md#L124)를 대조해 타당한 항목을 코드와 테스트에 반영한다. 자동 전이와 HALF_OPEN 허가 반납, 승인만 집계하는 계약을 유지한다.

## M-1. 스레드 인터럽트를 결제사 포화로 기록한다

[ResilientPaymentGateway L44–47](../../../src/main/java/com/paymentlab/gateway/adapter/ResilientPaymentGateway.java#L44)

Resilience4j 2.4.0의 SemaphoreBulkhead는 대기 시간이 0이어도 시간 제한이 있는 Semaphore.tryAcquire를 쓴다. InterruptedException을 잡으면 인터럽트 플래그를 복원하고 false를 반환한다. 실제 ProviderCircuits에서 현재 스레드를 interrupt한 뒤 확인한 결과 허가 false, 가용 자리 20, 인터럽트 true였다.

래퍼는 이 경우도 BULKHEAD_FULL로 반환한다. TX2가 성공하면 잘못된 사유로 FAILED가 확정되며 Task 7에서는 우회 대상이 된다. 같은 스레드에서 인터럽트가 유지되면 다음 결제사도 허가에 실패할 수 있다.

- 허가 실패 시 회로 허가는 반드시 반납한다. 인터럽트가 설정돼 있으면 플래그를 보존하고 요청 중단을 호출자에게 전파해 기존 복구 경로로 넘기는 방안을 권장한다. 포화와 구분하고 우회하지 않는다.
- 별도 스레드에서 인터럽트 상태로 호출해 delegate 0회, 회로 집계 불변, HALF_OPEN 허가 보존, 인터럽트 유지와 포화 오분류 방지를 검증한다.

## L-1. 느린 성공만으로 회로가 열릴 수 있다

[ProviderCircuits L25–34](../../../src/main/java/com/paymentlab/gateway/routing/ProviderCircuits.java#L25)

라이브러리의 느린 호출 비율 조건이 기본값으로 남아 있다. 기본 회로에 tryAcquirePermission 후 onSuccess(61, SECONDS)를 10회 기록하니 실패 0건으로 OPEN이 됐다. 실제 HTTP 요청을 61초간 보낸 실험은 아니다. 기본 읽기 제한 2초에서는 가능성이 낮지만 제한 연장이나 긴 프로세스 정지 시 정상 거절도 회로를 열 수 있다.

- 설계대로 결과 기반으로만 열려면 느린 호출 임계 시간을 실질적으로 도달하지 않는 안전한 범위로 명시한다. 지연도 장애로 볼 의도라면 설계와 운영 문서에 조건을 명시한다.
- 실제 대기 없이 합성 duration으로 성공만 누적했을 때의 전이를 검증한다.

## L-2. 결제사 격리와 예외 후 자리 반환을 검증하는 테스트가 부족하다

[ResilientPaymentGatewayTest](../../../src/test/java/com/paymentlab/gateway/adapter/ResilientPaymentGatewayTest.java#L108)

승인 요청은 A만 사용한다. 예외 전파 테스트는 동시 허용 20에서 10회 호출하므로 자리를 한 번도 반환하지 않아도 통과한다.

- A가 OPEN이거나 한 자리를 점유한 상태에서 B 승인 성공과 양쪽 집계 분리를 검증한다.
- 동시 허용 1에서 delegate 예외 직후 다음 정상 호출이 성공하고 가용 자리가 1로 복구되는지 검증한다.

## 검증

ResilientPaymentGatewayTest, GatewayConfigTest, PaymentNotSentTest 선택 실행과 커밋 공백 검사 통과. 별도 로컬 Java 실험으로 M-1의 라이브러리 반환값과 L-1의 상태 전이를 확인했다. 전체 회귀 테스트는 실행하지 않았다.
