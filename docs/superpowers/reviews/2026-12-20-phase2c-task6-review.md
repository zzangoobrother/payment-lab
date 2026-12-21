# Phase 2c Task 6 코드 리뷰 — 카드 유형 기반 라우팅과 503

2026-12-20 · bbb75b9 · High 0건, Medium 0건, Low 2건

## Claude Code 작업 요청

[Task 6](../plans/2026-12-20-phase2c-routing.md#L280)과 대조해 아래 테스트 보완 사항을 검토하고 타당한 항목을 반영한다. Task 7 우회 루프는 별도 작업으로 유지한다. GENERAL의 기존 멱등 해시, 멱등 재생·검증·활성 결제 검사 이후의 503 판정은 유지한다.

## L-1. 정책 테스트 도우미가 UTC 입력 규칙을 따르지 않는다

[TestRoutePolicies L48](../../../src/test/java/com/paymentlab/support/TestRoutePolicies.java#L48) · [계획 공통 제약 L29](../plans/2026-12-20-phase2c-routing.md#L29)

activate가 DATETIME(6)인 created_at에 Timestamp.from(Instant.now())를 전달한다. 계획에서 JVM 시간대에 따른 변환 차이를 피하기 위해 금지한 방식이다. 현재 정책 선택은 created_at을 사용하지 않아 라우팅 결과에는 영향이 없다. UTC 기준 LocalDateTime으로 바꾸고 가능하면 테스트용 Clock을 사용한다.

## L-2. TX1이 넘기는 남은 후보와 정책 버전의 조합을 검증하지 않는다

[PaymentPreparation L112–115](../../../src/main/java/com/paymentlab/payment/application/PaymentPreparation.java#L112) · [PaymentRoutingTest](../../../src/test/java/com/paymentlab/payment/PaymentRoutingTest.java)

현재 테스트는 최초 승인 대상과 DB에 저장된 정책 버전을 확인한다. PaymentService가 아직 remainingProviders를 사용하지 않아 TX1이 빈 목록이나 첫 결제사를 포함한 목록을 반환해도 통과한다. 현재 subList 구현은 올바르다.

- prepareAndClaim 반환값에서 GENERAL은 A와 [B], PREMIUM은 B와 [A], A 강제 OPEN 시 GENERAL은 B와 빈 목록인지 확인한다. policyVersion은 최초 승인 시도의 저장값과 같아야 한다.
- 같은 키 재생은 ownedByCaller=false, request와 policyVersion은 null, remainingProviders는 빈 목록인지 확인한다.

## 검증

PaymentRoutingTest, PaymentApiTest, PaymentNotSentTest, PayloadHasherTest, GatewayConfigTest, RecoveryLeaseCheckTest 선택 실행 및 커밋 공백 검사 통과. 전체 회귀 테스트는 실행하지 않았다.
