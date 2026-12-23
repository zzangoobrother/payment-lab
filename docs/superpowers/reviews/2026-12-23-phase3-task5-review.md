# Phase 3 Task 5 코드 리뷰 — 다중 Leg 원장 검증과 RECOVERING

2026-12-23 · `23885df` · P1 1건, P2 2건 · **수정 후 승인 권장**

## Claude Code 작업 요청

[Task 5 구현 계획](../plans/2026-12-23-phase3-point.md#L223)과 [설계서 §5.1·§5.7·§5.9](../specs/2026-12-22-phase3-point-design.md)를 대조해 아래 세 지적을 검토한다. 잘못된 호출이 허용되는 조건을 도메인 테스트로 먼저 재현하고 타당한 지적을 코드와 테스트에 반영한다. P1-1은 Task 9 보상 취소 구현 전에 해소한다.

기존 Leg별 승인·취소 금액 검증, 카드 Attempt 근거 검사, POINT 단독 결제의 직접 전이, 일반 카드 결제의 동작을 유지한다. 완료 후 항목별 변경 위치, 수정 전후 테스트 결과, 미반영 사유와 남은 결정을 보고한다.

## P1-1. POINT Leg 전용 실패 근거로 결제 전체를 FAILED로 확정할 수 있다

[FailureEvidence](../../../src/main/java/com/paymentlab/payment/domain/FailureEvidence.java#L11) · [Payment.markFailed](../../../src/main/java/com/paymentlab/payment/domain/Payment.java#L173) · [PaymentPreparation의 활성 결제 검사](../../../src/main/java/com/paymentlab/payment/application/PaymentPreparation.java#L152)

`POINT_CONFIRMATION_FAILED`는 POINT Leg 전용이다. 현재 markFailed는 COMPENSATED 외의 모든 근거를 PROCESSING과 UNKNOWN에서 받아들인다. 리뷰 당시 운영 코드에 이 잘못된 호출은 없었다. 향후 카드 승인 후 포인트 확정 실패를 이 근거로 Payment에 직접 반영하면 카드 승인이 남은 상태에서 같은 주문의 새 결제가 허용된다.

실패 근거별 허용 범위를 명시한다. 새 enum 값이 추가될 때 허용 범위를 다시 검토할 수 있도록 default 없는 switch를 권장한다.

| 실패 근거 | Payment.markFailed 허용 상태 |
|---|---|
| GATEWAY_DECLINED, CONFIRMED_NOT_PROCESSED, ALL_ROUTES_NOT_SENT | PROCESSING, UNKNOWN |
| COMPENSATED | RECOVERING |
| POINT_CONFIRMATION_FAILED | 모든 Payment 상태에서 거부. POINT Leg의 fail에서만 허용 |

**검증** — [PaymentTest](../../../src/test/java/com/paymentlab/payment/domain/PaymentTest.java)에서 PROCESSING과 UNKNOWN 각각에 대해 POINT_CONFIRMATION_FAILED를 전달한다. 기존 updatedAt과 다른 시각으로 호출하고 IllegalStateException 발생 후 상태와 updatedAt이 그대로인지 확인한다. POINT Leg의 실패 처리와 Payment의 RECOVERING → FAILED(COMPENSATED) 정상 경로도 유지한다.

## P2-1. POINT Leg에서 카드 Attempt 지정과 승인 경로를 차단한다

[PaymentLeg L68~112](../../../src/main/java/com/paymentlab/payment/domain/PaymentLeg.java#L68) · [PaymentLegTest](../../../src/test/java/com/paymentlab/payment/domain/PaymentLegTest.java)

PROCESSING 상태의 POINT Leg에서 assignActiveAttempt(100L)와 approve()를 차례로 호출하면 활성 Attempt가 있는 APPROVED 상태가 된다. switchActiveAttemptForFailover에도 결제 수단 검사가 없다.

- assignActiveAttempt, switchActiveAttemptForFailover, approve에 기존 `requireMethod(PaymentMethod.CARD)` 검사를 적용한다. POINT 승인은 approvePoint를 사용한다.
- **검증** — 세 메서드의 잘못된 호출을 각각 검증한다. 거부 후 상태와 activeAttemptId가 호출 전과 같아야 한다. 우회 교체 테스트에서는 다른 조건 때문에 먼저 거부되지 않도록 수단 검사 실패를 확인한다. 기존 CARD 승인·우회와 POINT 승인·취소 테스트도 통과해야 한다.

## P2-2. POINT 원장의 Attempt와 sourceRef를 검증한다

[Payment.requireLegLedgers](../../../src/main/java/com/paymentlab/payment/domain/Payment.java#L199) · [PaymentEntry](../../../src/main/java/com/paymentlab/payment/domain/PaymentEntry.java) · [CardLedgerEvidence](../../../src/main/java/com/paymentlab/payment/domain/CardLedgerEvidence.java)

기존 팩토리는 정상적인 POINT 원장을 만든다. 다만 Payment는 action·Leg ID·금액이 맞으면 카드 Attempt가 연결됐거나 sourceRef가 잘못된 POINT 원장도 받아들인다. 카드 전용 근거 검사에서는 POINT를 다루지 않는다.

| POINT 원장 | attemptId | sourceRef |
|---|---|---|
| AUTHORIZE | null | `POINT:USE:<legId>` |
| CANCEL | null | `POINT:RESTORE:<legId>` |

- markPaid에서는 승인 원장을, markCanceled에서는 기존 승인과 취소 원장을 모두 검사한다. PaymentEntry 팩토리와 검증 코드가 참조 문자열 생성 규칙을 공유하도록 한다.
- **검증** — 다른 필드는 정상으로 유지하고 attemptId 또는 sourceRef 하나만 잘못된 원장을 테스트에서 구성한다. 다른 Leg ID가 들어간 참조와 USE·RESTORE 접두사가 뒤바뀐 경우도 포함한다. 거부 시 I-02·I-03 오류 접두사와 Payment 상태·updatedAt 불변을 확인한다. 테스트용 손상 주입 코드를 운영 API에 추가하지 않는다.

## 검증 범위와 완료 기준

리뷰 당시 HEAD `4ced108`에서 아래 선별 테스트 184건이 통과했다. 실패·오류·건너뜀은 모두 0건이었다. 전체 회귀 테스트와 위 신규 사례는 당시 실행하지 않았다. 수정 후 선별 테스트와 전체 테스트를 각각 실행해 결과를 구분해 기록한다.

```bash
./gradlew --offline :test \
  --tests 'com.paymentlab.payment.domain.*' \
  --tests '*GatewayConfigTest' \
  --tests '*RoutePolicyCacheTest' \
  --tests '*PaymentServiceIntegrationTest' \
  --tests '*CancelServiceIntegrationTest' \
  --rerun-tasks

./gradlew --offline :test --rerun-tasks
```
