# Phase 2c Task 8 코드 리뷰

대상 커밋 `c8b678d` · [설계 §5.8](../specs/2026-12-20-phase2c-routing-design.md#58-취소)

## Claude Code 작업 요청

### 1. Medium — 같은 키의 동시 취소에서 재생보다 503이 앞설 수 있음

[CancelPreparation.java L72–77, L119](../../../src/main/java/com/paymentlab/payment/application/CancelPreparation.java#L72) · [IdempotentPrepare.java](../../../src/main/java/com/paymentlab/payment/application/IdempotentPrepare.java)

코드 경로 분석으로 확인한 경합입니다. 다음 순서를 래치로 고정해 수정 전 실패를 먼저 확인하세요.

1. 요청 X가 멱등 행이 없음을 확인한 뒤 Payment 잠금 직전에 멈춥니다. afterChannelRead는 멱등 조회 전이므로 저장소 spy 등으로 X의 잠금 호출 직전에만 대기시킵니다.
2. 같은 결제와 키로 요청 Y를 실행합니다. 결제사가 취소를 거절해 PAID로 복귀하고 멱등 행이 남습니다.
3. 원승인 결제사 회로를 FORCED_OPEN으로 바꾸고 X를 재개합니다.
4. X는 PAID를 보고 start로 진입합니다. 이번에 추가된 503 예외가 멱등 행 INSERT보다 먼저 발생하므로 기존 유일 제약 충돌 시 재생 경로를 타지 못합니다.

OPEN 분기에서 예외를 던지기 전에 같은 키를 다시 조회해 행이 있으면 기존 replay로 해시 검증과 재생을 수행하세요. READ_COMMITTED에서 Y가 커밋한 행이 보입니다. 기존 유일 제약 처리도 유지합니다. X의 결과는 REJECTED이고 취소 시도와 외부 취소 요청은 총 1건이어야 합니다. 새 키는 여전히 503이어야 합니다.

### 2. Low — UNKNOWN 우선순위 테스트에서 원거래 회로가 닫혀 있음

[CancelCircuitTest.java L182–195](../../../src/test/java/com/paymentlab/payment/CancelCircuitTest.java#L182)

A를 FORCED_OPEN으로 바꾼 뒤 O-CC7을 결제하므로 라우터가 A를 건너뜁니다. 실제 승인 결제사가 열려 있는 상황에서 409가 우선하는지 검증하지 못합니다. 두 결제를 모두 A가 닫힌 동안 준비한 뒤 A를 열고 검증하세요. 가능하면 응답 유실로 실제 UNKNOWN을 만들어 결제와 시도 상태를 일치시키세요.

### 3. Low — 확정 미처리 테스트에서 복구 작업이 PENDING으로 남음

[CancelCircuitTest.java L134–147](../../../src/test/java/com/paymentlab/payment/CancelCircuitTest.java#L134) · [CancellationRecoveryApplier.java L106–107](../../../src/main/java/com/paymentlab/recovery/application/CancellationRecoveryApplier.java#L106)

테스트는 applier.cancelNotProcessed만 직접 호출해 실제 복구 시 함께 수행되는 task.complete를 생략합니다. 테스트 시계를 진행하고 복구 작업자를 통해 확정 미처리로 전환하세요. 첫 취소 작업 DONE과 leg.active_attempt_id가 첫 취소 시도인 점을 확인한 뒤 기존 새 키 거절·회복 검증을 유지하세요.

## 검증 범위

`./gradlew --offline :test --tests '*Cancel*' --rerun-tasks` 88건 통과(CancelCircuitTest 6건 포함). `git diff HEAD^ HEAD --check` 통과. 전체 테스트와 1번 경합 재현은 실행하지 않았습니다.
