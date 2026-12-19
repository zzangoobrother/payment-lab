# Phase 2b Task 7 코드 리뷰 — 취소 조회 처리기

2026-12-19 · High 0건, Medium 1건, Low 3건 · **M-1 수정 후 Task 8 진행 권장**

## Claude Code 작업 요청

커밋 `0704e68`, `1eec5cc`를 [구현 계획 Task 7](../plans/2026-12-19-phase2b-cancel.md#L375)과 [취소 조회 반영 규칙 §5.5](../specs/2026-12-19-phase2b-cancel-design.md#L286)에 대조한다. M-1은 기존 코드에서 실패하는 테스트를 먼저 작성하고 수정 후 통과를 확인한다. L-1~L-3은 [CancellationRecoveryTest](../../../src/test/java/com/paymentlab/recovery/application/CancellationRecoveryTest.java)에 보강한다. 완료 후 항목별 변경 내용, 미반영 사유, 실제 실행한 테스트와 결과를 보고한다.

## Medium

### M-1. 취소 조회 결과를 반영할 때 원 승인 거래 ID를 다시 확인하지 않는다

[RecoveryClaimer.java L89](../../../src/main/java/com/paymentlab/recovery/application/RecoveryClaimer.java#L89) · [RecoveryGuard.java L33–43](../../../src/main/java/com/paymentlab/recovery/application/RecoveryGuard.java#L33) · [CancellationRecoveryApplier.java L60](../../../src/main/java/com/paymentlab/recovery/application/CancellationRecoveryApplier.java#L60) · [설계 §5.1](../specs/2026-12-19-phase2b-cancel-design.md#L155)

선점 시 AUTHORIZE 원장이 가리키는 승인 Attempt에서 `originalExtTxId`를 읽어 조회 요청에 담는다. 반영 시에는 provider, merchantRequestId, requestedAt만 대조한다. 정상 경로에서 확정된 승인 Attempt는 바뀌지 않지만, 선점 이후 원장 참조나 승인 거래 ID가 비정상적으로 변경되면 이전 원거래에 대한 조회 결과로 현재 결제를 확정할 수 있다.

**수정 권고** — 취소 반영 트랜잭션에서 기존 공통 검사를 통과한 뒤 도메인을 변경하기 전에, 잠근 Leg의 ID로 `findAuthorizationReferenceByLegId(leg.id())`를 다시 호출한다. 승인 Attempt에 별도 잠금을 추가할 필요는 없다. 승인 참조가 없거나 원거래 ID가 누락됐거나 선점 값과 다르면 기존 폐기 경로로 `REQUEST_MISMATCH`를 남기고 반환한다. 실제 ID 값은 로그에 넣지 않는다. 이미 처리됐거나 version·owner가 바뀐 작업은 기존 정상 경합 판정을 유지한다. 승인 조회 경로에서는 이 추가 쿼리를 실행하지 않는다.

**회귀 테스트** — `originalExtTxIdMismatchDiscardsCancellationResult()`

1. 결제사에 취소 성공이 저장됐지만 앱은 CANCELING인 결제를 준비한다. 작업을 선점하고 처리기로 실제 Canceled 결과를 받아 둔다.
2. 반영 직전에 테스트 SQL로 AUTHORIZE 원장이 가리키는 **승인 Attempt**의 `ext_tx_id`만 변경한다. 취소 Attempt, 작업 version과 lease_owner는 유지한다.
3. 선점 당시 받은 결과를 반영한다. Payment·Leg·취소 Attempt의 상태가 그대로이고 CANCEL 원장은 0건이며 작업이 DONE으로 바뀌지 않았는지 확인한다.
4. 현재 폐기 로그에서 `REQUEST_MISMATCH`와 거래 ID 비노출을 확인한다. Task 8에서 실패 기록기가 도입되면 해당 사유가 기록되는지도 검증한다.

## Low

### L-1. Rejected의 금액 불일치도 미확정으로 유지되는지 검증한다

[취소 반영기 L69–84](../../../src/main/java/com/paymentlab/recovery/application/CancellationRecoveryApplier.java#L69) · [기존 금액 불일치 테스트 L275](../../../src/test/java/com/paymentlab/recovery/application/CancellationRecoveryTest.java#L275)

현재 두 확정 분기 모두 금액을 대조하지만 기존 테스트는 Canceled만 다룬다. Rejected에서 검증이 빠지면 PAID로 복귀해 새 취소를 허용할 수 있다.

`inquiryRejectedAmountMismatchKeepsCanceling()`을 추가하거나 기존 테스트를 파라미터화한다. Mock 취소 행을 REJECTED로 바꾸고 유효한 reject_code, null인 cancel_ext_tx_id, 요청과 다른 양의 amount를 설정한다. 조회 후 Payment·Leg는 CANCELING, Attempt는 UNKNOWN, CANCEL 원장은 0건이어야 한다. 작업은 PENDING으로 재예약되고 last_outcome은 AMOUNT_MISMATCH, apply_failure_count는 0이어야 한다.

### L-2. 새 작업자가 PENDING을 유지하는 동안 이전 작업자의 결과를 차단한다

[기존 stale 테스트 L353](../../../src/test/java/com/paymentlab/recovery/application/CancellationRecoveryTest.java#L353) · [공통 검사 L26–43](../../../src/main/java/com/paymentlab/recovery/application/RecoveryGuard.java#L26)

기존 테스트는 B가 작업을 DONE으로 만든 뒤 A의 결과를 전달하므로 TASK_NOT_PENDING에서 종료된다. version과 owner가 바뀐 PENDING 작업을 보호하는 경로도 검증한다.

`staleCancelResultIsDiscardedWhileNewOwnerIsPending()`에서 A가 선점하고 Canceled 결과를 받은 뒤 테스트 시계를 lease 만료 이후로 옮긴다. B가 재선점한 직후 작업 행을 저장해 두고, B가 반영하기 전에 A의 결과를 먼저 반영한다. 작업은 PENDING이며 B의 version·lease_owner가 유지되고 Payment·Leg는 CANCELING, CANCEL 원장은 0건이어야 한다. 이어서 B가 정상 반영하면 CANCELED, DONE, CANCEL 원장 1건인지 확인한다. 이 순서에서는 version이 먼저 달라지므로 OWNER_CHANGED 분기 자체를 검증하려면 version을 유지하고 owner만 다르게 한 별도 사례를 사용한다.

### L-3. 취소 충돌에 다시 진입할 때 WARN이 한 번 더 남는지 검증한다

[RecoveryGuard.java L73](../../../src/main/java/com/paymentlab/recovery/application/RecoveryGuard.java#L73) · [기존 충돌 테스트 L243](../../../src/test/java/com/paymentlab/recovery/application/CancellationRecoveryTest.java#L243)

현재 테스트는 연속 충돌 시 WARN 중복 억제를 확인한다. 같은 작업에서 각 재예약 시각까지 테스트 시계를 옮기고 아래 순서로 조회한다. 중간 통신 실패는 게이트웨이 대역에서 Failed를 한 번 반환해 재현할 수 있다.

| 조회 결과 | last_outcome | 누적 취소 충돌 WARN |
|---|---|---:|
| Conflict | CANCEL_CONFLICT | 1 |
| Conflict | CANCEL_CONFLICT | 1 |
| Failed | INQUIRY_FAILED | 1 |
| Conflict | CANCEL_CONFLICT | 2 |

가능하면 충돌 재예약과 afterCommit 콜백 등록 뒤 반영 트랜잭션을 롤백한 경우 WARN이 추가되지 않는지도 검증한다.

## 유지할 동작과 Task 8 범위

- Payment → Leg → Attempt → 작업 순서로 잠근다. SENDING과 UNKNOWN 양쪽에서 확정 결과를 반영하고, NOT_FOUND_FINAL은 WINDOWED에서만 NOT_SENT로 확정한다.
- 결제사 충돌과 금액 불일치는 미확정으로 재예약한다. 해당 사유에 진입할 때만 커밋 후 경고한다.
- [Task 8](../plans/2026-12-19-phase2b-cancel.md#L415)에서 조회 전·반영 시 taskType과 operation 검사, 미등록 유형 처리, 반영 실패 기록·백오프·PARKED 격리, 늦은 TX2 처리를 구현한다. 이번에는 M-1의 원거래 ID 대조와 결과 폐기까지 확인한다.

## 검증 기록과 수정 후 확인

리뷰 시점에 앱 전체 테스트 **356건 통과**, 실패·오류·건너뜀 각 0건을 확인했다. CancellationRecoveryTest 13건이 포함된 수치다. `git diff --check 8231ebe`도 통과했다. M-1은 코드와 설계 대조로 확인했으며 위 신규 재현 테스트는 실행 전이다.

수정 후 아래 명령으로 취소·승인 복구 테스트와 앱 전체 회귀를 확인한다.

```sh
./gradlew --offline :test --tests '*CancellationRecoveryTest' --tests '*RecoveryWorkerTest' --rerun-tasks
./gradlew --offline :test --rerun-tasks
git diff --check
```
