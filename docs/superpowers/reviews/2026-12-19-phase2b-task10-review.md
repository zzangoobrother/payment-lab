# Phase 2b Task 10 코드 리뷰 — T08a 인수 테스트와 운영 문서

2026-12-20 · High 0건, Medium 2건, Low 3건 · **M-1과 M-2 수정 후 Phase 2b 완료 권장**

## Claude Code 작업 요청

커밋 `99b3783`을 [구현 계획 Task 10](../plans/2026-12-19-phase2b-cancel.md#L518)과 [설계 §8](../specs/2026-12-19-phase2b-cancel-design.md#L435)에 대조한다. M-1과 M-2의 운영 절차를 먼저 고치고 L-1~L-3의 테스트와 문서도 보완한다. 이번 리뷰에서 인수 테스트 6개가 검증하는 기능의 결함은 발견되지 않았다. 작업 범위는 README, decisions.md와 취소 인수 테스트다. 완료 후 항목별 변경 내용, 미반영 사유, 실제 실행한 검증과 결과를 보고한다.

## Medium

### M-1. 반영 실패 점검 절차에 이전 로그와 재시도 방식이 남아 있다

[README 복구 설정](../../../README.md#L81) · [복구 작업 점검](../../../README.md#L127) · [RecoveryWorker.java L123–144](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L123) · [RecoveryFailureRecorder.java L63](../../../src/main/java/com/paymentlab/recovery/application/RecoveryFailureRecorder.java#L63)

README는 운영자가 `복구 작업 처리 실패`를 검색하고 lease 만료를 기다리도록 안내한다. Task 8 이후에는 실패를 별도 트랜잭션에서 기록하고 재예약한다. 이전 안내를 따르면 장애 로그를 놓치거나 PARKED 작업이 자동으로 처리되기를 기다릴 수 있다.

**수정 권고** — 기존 선점 실패 설명은 유지하고 다음 구분을 반영한다.

| 상황 | 실제 로그 | 후속 처리 |
|---|---|---|
| 조회 중 앱 예외 | `복구 조회 실패` | INQUIRY_EXCEPTION 기록 후 재예약 또는 격리 |
| 반영 트랜잭션 롤백 | `복구 반영 실패` | APPLY_ROLLBACK 기록 후 재예약 또는 격리 |
| 실패 기록기까지 실패 | `복구 실패 기록 실패` | 기존 lease 만료 후 재선점 |
| 연속 실패 상한 도달 | `복구 작업을 격리했습니다` | PARKED 전환 후 자동 선점 중단, 원인 확인과 운영자 재시도 |

복구 설정 표에 [payment.recovery.max-apply-failures](../../../src/main/resources/application.yml#L38)의 기본값 3을 추가한다. 승인과 취소 모두 기본 설정에서 첫 실패 후 약 5초, 둘째 실패 후 약 15초 뒤 재시도하며 jitter가 적용되고 셋째 실패 시 격리된다. 결제사 미확정 결과와 정상 경합은 연속 반영 실패 횟수에 포함되지 않는다. 운영 재시도가 성공해도 조회가 예약된 단계이므로 이후 작업 상태와 결제 결과를 확인하도록 안내한다.

### M-2. 결제사 기록 유실 대응에서 취소와 PARKED 작업이 빠져 있다

[README 기록 보존 전제](../../../README.md#L117) · [CancellationStore.java L125–149](../../../mock-gateway/src/main/java/com/mockpg/CancellationStore.java#L125) · [취소 조회 반영 규칙](../specs/2026-12-19-phase2b-cancel-design.md#L286)

결제사가 취소를 저장한 뒤 응답이 유실되면 앱에는 CANCELING이 남는다. 이때 Mock DB가 취소 이전 시점으로 복원돼 해당 취소와 다른 취소 성공 기록이 모두 사라지면, 기한 후 조회가 NOT_PROCESSED를 저장하고 NOT_FOUND_FINAL을 반환할 수 있다. 앱은 이를 NOT_SENT로 확정하고 결제를 PAID로 되돌린다. 기존 PENDING 중심의 대조 절차로는 격리된 미확정 거래도 놓칠 수 있다. 이 시나리오는 코드 경로에서 확인했고 실제 DB 유실 실험은 하지 않았다.

**README에 반영할 절차**

1. 기록 유실이나 복원 시점 불일치가 의심되면 복구 작업자, 신규 결제·취소 요청, 운영자 재시도를 중단한다. 기한 후 조회 자체가 판정을 저장할 수 있음을 설명한다.
2. 결제사 측 승인·취소 원장과 앱의 AUTHORIZE·CANCEL 시도를 함께 대조한다. SENDING·UNKNOWN 시도와 PENDING·PARKED 작업을 모두 점검한다.
3. 복원 영향 기간에 이미 FAILED로 확정된 승인과 NOT_SENT로 확정된 취소도 확인한다. 미확정 작업만 조회하면 이미 닫힌 건을 찾을 수 없다.
4. 기록의 일관성을 확인한 뒤 요청 유입과 작업자를 재개한다. 잘못 확정된 거래의 정정 기능은 [Phase 4 이월 결정](../specs/2026-12-19-phase2b-cancel-design.md#L439)을 유지한다.

## Low

### L-1. 원장 INSERT 이후에도 취소 반영 전체가 롤백되는지 검증한다

[CancelAcceptanceTest.java L337–399](../../../src/test/java/com/paymentlab/acceptance/CancelAcceptanceTest.java#L337) · [AttemptResultApplier.java L72–79](../../../src/main/java/com/paymentlab/payment/application/AttemptResultApplier.java#L72)

현재 parkedTaskRecoveredByOperatorRetry는 applier.cancel 실행 전에 예외를 던진다. 실패 횟수·격리·운영자 재시도는 검증되지만 원장이 저장된 뒤 앞선 변경이 모두 롤백되는지는 확인할 수 없다.

**수정 권고** — 기존 스파이의 doAnswer에서 실제 메서드를 호출한 직후 같은 반영 트랜잭션 안에서 예외를 던진다. 실제 메서드의 saveAndFlush를 거쳐 INSERT가 실행된 뒤 실패하도록 한다.

```java
invocation.callRealMethod();
throw new IllegalStateException("apply-boom");
```

**검증** — 매회 worker.runOnce가 반환한 뒤 DB를 다시 읽어 아래 값을 단언한다. 원장 수는 대상 결제의 CANCEL만 집계한다.

| 실패 횟수 | Payment / Leg | 취소 Attempt | CANCEL 원장 | apply_failure_count | 작업 |
|---|---|---|---:|---:|---|
| 1 | CANCELING / CANCELING | UNKNOWN | 0 | 1 | PENDING |
| 2 | CANCELING / CANCELING | UNKNOWN | 0 | 2 | PENDING |
| 3 | CANCELING / CANCELING | UNKNOWN | 0 | 3 | PARKED |

격리 후 자동 선점 0건, 운영 API의 목록·재시도와 감사 로그 검증을 유지한다. 장애를 해제하고 재시도한 뒤 CANCELED, 작업 DONE, CANCEL 원장 1건, 결제사 취소 호출 누적 1회까지 확인한다.

### L-2. next_check_at 변경 규칙을 재예약 사유별로 구분한다

[decisions.md L172](../../spec/decisions.md#L172) · [CancellationRecoveryApplier.java L143–147](../../../src/main/java/com/paymentlab/recovery/application/CancellationRecoveryApplier.java#L143)

현재 문구는 모든 재예약에서 Attempt의 next_check_at이 유지되는 것으로 읽힌다. 다음과 같이 수정한다.

> 반영 실패 재예약과 운영자 재시도에서는 Attempt의 next_check_at을 변경하지 않는다. 결제사 미확정 결과를 정상 반영해 재예약할 때는 금액 불일치와 취소 충돌을 포함해 next_check_at을 작업의 next_run_at과 같은 시각으로 갱신한다. 실제 선점 기준은 작업의 next_run_at이다.

### L-3. README의 프로젝트 소개·취소 응답·초기화 범위를 갱신한다

- [프로젝트 소개](../../../README.md#L3)에 Phase 2b까지 구현한 카드 전액 취소, 응답 유실 복구, 멱등성·동시 요청 제어, 작업 격리와 운영자 재시도, Mock 장애 시나리오 검증을 반영한다. Phase 2b 계획 링크도 추가한다.
- [취소 응답 표](../../../README.md#L73)에 아래 항목을 반영한다. 특히 422를 받았다고 항상 결제사가 명시적으로 거절한 것은 아니다.
- [테스트 전용 초기화 안내](../../../README.md#L185)에 [ResetAdminController](../../../mock-gateway/src/main/java/com/mockpg/ResetAdminController.java)가 승인·미처리 기록과 함께 취소 기록 및 취소 장애 예약도 삭제한다고 명시한다.

| 응답 | 조건 |
|---|---|
| 400 IDEMPOTENCY_KEY_REQUIRED | 멱등 키 누락 또는 공백 |
| 400 INVALID_REQUEST | 숫자로 변환할 수 없는 paymentId 또는 100자 초과 멱등 키 |
| 404 PAYMENT_NOT_FOUND | 대상 결제 없음 |
| 409 IDEMPOTENCY_KEY_REUSED | 같은 channel의 취소 키를 다른 paymentId에 사용 |
| 422 CANCEL_REJECTED | 결제사 거절 또는 거절·미처리 확정으로 PAID에 돌아온 결제를 같은 취소 키로 다시 취소 요청한 경우. 새 취소에는 새 키 사용 |

## 검증 기록과 수정 후 확인

리뷰 시점의 클린 빌드에서 앱 422건과 Mock Gateway 92건, 총 **514건 통과**를 확인했다. 실패·오류·건너뜀은 모두 0건이었다. 인수 테스트 15건과 혼합 작업자 테스트 1건을 별도로 5회 반복해 **80/80 통과**했다. `git diff --check 80f4a5e HEAD`도 통과했다. 이 수치는 L-1 보강 전 결과다.

수정 후 아래 명령으로 취소 인수 테스트, 전체 빌드, 반복 검증을 수행한다. README의 로그 문구와 설정 기본값은 구현과 직접 대조한다.

```sh
./gradlew --offline :test --tests '*CancelAcceptanceTest' --rerun-tasks
./gradlew --offline clean build
for run in 1 2 3 4 5; do
  ./gradlew --offline :test --tests '*AcceptanceTest' --tests '*ConcurrencyAcceptanceTest' \
    --tests '*CancellationRecoveryTest.mixedTasksAreEachAppliedOnce' --rerun-tasks || break
done
git diff --check
```
