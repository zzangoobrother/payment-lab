# Phase 2b Task 8 코드 리뷰 — 반영 실패 재예약·격리와 늦은 TX2

2026-12-19 · High 0건, Medium 1건, Low 3건 · **M-1 수정 후 Task 9 진행 권장**

## Claude Code 작업 요청

커밋 `ccaf675`을 [구현 계획 Task 8](../plans/2026-12-19-phase2b-cancel.md#L415)과 [취소 설계 §5.3](../specs/2026-12-19-phase2b-cancel-design.md#L236) 및 [§5.6](../specs/2026-12-19-phase2b-cancel-design.md#L312)에 대조한다. M-1은 아래 재현 절차를 저장소의 정식 회귀 테스트로 추가하고, 기존 코드에서 실패를 확인한 뒤 수정한다. L-1~L-3도 함께 검토해 반영한다. 완료 후 항목별 수정 내용, 미반영 사유, 실행한 테스트와 결과를 보고한다.

## Medium

### M-1. DONE 작업에 늦은 TX2가 도착하면 결제 상태와 원장이 변경된다

[RecoveryTaskService.java L35–54](../../../src/main/java/com/paymentlab/recovery/application/RecoveryTaskService.java#L35) · [PaymentCompletion.java L51–62](../../../src/main/java/com/paymentlab/payment/application/PaymentCompletion.java#L51) · [CancelCompletion.java L68–101](../../../src/main/java/com/paymentlab/payment/application/CancelCompletion.java#L68) · [설계의 DONE 처리 규칙](../specs/2026-12-19-phase2b-cancel-design.md#L243)

정상 처리된 DONE 작업은 Attempt도 이미 확정돼 있어 기존 SENDING 검사에서 걸러진다. 하지만 설계는 DONE과 SENDING이 함께 남은 예외 상황에서도 모든 변경을 금지한다. 현재 승인·취소 TX2는 도메인 전이와 원장 기록을 먼저 수행하고 그 뒤에 작업을 잠근다. 작업 서비스가 DONE에서 아무 작업도 하지 않고 반환하면 앞선 변경은 그대로 커밋된다.

**리뷰에서 재현한 결과** — 저장소 외부의 임시 통합 테스트 두 건 모두 무변경 단언에 실패했다. 아래 원장 건수는 승인에서는 AUTHORIZE, 취소에서는 CANCEL만 집계한 값이다.

| 경로 | 기대한 Payment / Attempt / 원장 건수 | 실제 Payment / Attempt / 원장 건수 |
|---|---|---|
| 승인 성공 | PROCESSING / SENDING / 0 | PAID / SUCCEEDED / 1 |
| 취소 성공 | CANCELING / SENDING / 0 | CANCELED / SUCCEEDED / 1 |

**재현 절차**

1. [RecoveryScenarios](../../../src/test/java/com/paymentlab/support/RecoveryScenarios.java)를 활용한다. 승인은 prepareSending 후 authorizeAtGateway로 성공 결과를 확보한다. 취소는 paidPayment 후 CancelPreparation.prepare와 gateway.cancel을 호출해 성공 결과를 확보한다. 두 경우 모두 TX2는 아직 실행하지 않는다.
2. 대상 작업에만 아래 SQL을 실행한다. 변경 행이 1건이고 Attempt가 SENDING인지 확인한다. 이 시점의 Payment·Leg·Attempt·작업 행과 원장 내역을 보관한다.

   ```sql
   UPDATE recovery_task SET state = 'DONE'
   WHERE attempt_id = ? AND task_type = ? AND state = 'PENDING';
   ```

3. 승인에는 PaymentCompletion.applyResult, 취소에는 CancelCompletion.applyResult를 호출한다. 커밋 뒤 DB를 다시 읽어 보관한 행과 원장이 모두 그대로인지 검증한다. 취소는 결과가 무시됐음을 나타내는 Optional.empty()도 확인한다.
4. 두 경로에 Unknown 결과를 전달하는 경우도 추가한다. UNKNOWN 전이와 next_check_at 설정이 모두 없어야 한다. 성공 두 건은 리뷰에서 재현했고 Unknown 두 건은 추가 검증 대상이다.

**수정 권고** — Payment → Leg → Attempt 순서의 잠금과 기존 소속·operation·상태·활성 시도 검사를 유지한다. 이어 같은 TX2 안에서 해당 작업을 잠그고 상태를 판정한 뒤 도메인 변경을 시작한다. 잠금 없는 사전 조회만으로 판정하면 조회와 변경 사이의 경합이 남는다. [RecoveryScheduling](../../../src/main/java/com/paymentlab/payment/application/RecoveryScheduling.java)을 통해 필요한 판정 기능을 제공해 payment 패키지가 recovery 구현에 직접 의존하지 않도록 한다.

| 잠근 작업 상태 | TX2 처리 |
|---|---|
| PENDING | 기존 확정·미확정 처리 유지 |
| PARKED, 확정 | 도메인 반영과 completeFromParked를 같은 트랜잭션에서 수행 |
| PARKED, 미확정 | Attempt와 결제 상태에 미확정 결과를 반영하고 작업 행은 그대로 유지 |
| DONE | 원장 저장·도메인 변경·금액 불일치 WARN 등록 전에 반환하고 현재 상태로 응답 |

## Low

### L-1. 실패 기록기 장애 이후 lease 만료와 재선점을 끝까지 검증한다

[RecoveryParkingTest.java L445–460](../../../src/test/java/com/paymentlab/recovery/application/RecoveryParkingTest.java#L445)

recorderFailureFallsBackToLeaseExpiry는 기록기 예외 직후의 lease 유지까지만 확인한다. 첫 반영과 기록에만 실패를 주입하고 이후 두 장애를 모두 해제한다. 기존 테스트의 승인 반영 실패 대역이 계속 예외를 던지지 않도록 주의한다.

- 기록 실패 직후 PENDING, apply_failure_count 0, 기존 lease_owner 유지와 예외 메시지 비노출을 확인한다.
- 테스트 시계를 lease_until까지 옮기면 선점 0건이어야 한다. 만료 판정은 엄격한 부등식이므로 lease_until을 지난 뒤 다시 실행한다.
- 재선점 1건, PAID, 작업 DONE, lease 해제, AUTHORIZE 원장 1건을 확인한다.

### L-2. PARKED 상태에서 뒤늦은 거절과 금액 불일치를 검증한다

[PaymentServiceIntegrationTest.java L458](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L458) · [CancelServiceIntegrationTest.java L229](../../../src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java#L229)

기존 성공·Unknown 테스트에 아래 분기를 추가한다. 취소 금액 불일치는 TX1 이후 CancelCompletion에 다른 양의 금액을 가진 결과를 직접 전달해 재현할 수 있다.

| 늦은 결과 | Payment / Leg | Attempt | 작업 | 신규 원장 |
|---|---|---|---|---|
| 승인 Declined | FAILED / FAILED | REJECTED | DONE | 0건 |
| 취소 Rejected, 금액 일치 | PAID / APPROVED | REJECTED | DONE | 0건 |
| 취소 Canceled, 금액 불일치 | CANCELING / CANCELING | UNKNOWN | PARKED | 0건 |
| 취소 Rejected, 금액 불일치 | CANCELING / CANCELING | UNKNOWN | PARKED | 0건 |

거절 확정 시 apply_failure_count는 0이 되고 parked_at과 last_failure는 보존돼야 한다. 금액 불일치 시 Attempt의 next_check_at은 현재 시각 + 5초로 설정하고, 작업의 next_run_at·retry_count·apply_failure_count·parked_at을 포함한 전체 행은 그대로인지 확인한다. 커밋 후 금액 불일치 WARN은 시도당 한 번이어야 한다.

### L-3. Task 8 이후 달라진 동작을 주석에 반영한다

- [CancelCompletion.java L24](../../../src/main/java/com/paymentlab/payment/application/CancelCompletion.java#L24)의 PARKED 처리 미지원 설명을 실제 확정·미확정 분기에 맞춰 수정한다. next_check_at과 next_run_at이 같다는 주석도 PENDING에만 해당한다.
- [RecoveryBackoff.java](../../../src/main/java/com/paymentlab/recovery/application/RecoveryBackoff.java)는 결제사 미확정 재예약에 retryCount + 1을 쓰고 반영 실패에는 증가 전 applyFailureCount를 쓴다고 설명한다. 첫 반영 실패는 0을 전달해 5초부터 시작한다.
- [RecoveryClaimer.java](../../../src/main/java/com/paymentlab/recovery/application/RecoveryClaimer.java)는 실패 기록 성공 시 백오프로 재예약하고 기록기까지 실패할 때 기존 lease 만료 후 재선점한다는 차이를 설명한다.

## 유지할 동작과 기존 테스트 변경 기록

[RecoveryFailureRecorder](../../../src/main/java/com/paymentlab/recovery/application/RecoveryFailureRecorder.java)는 별도 REQUIRES_NEW 트랜잭션에서 작업만 잠그며 PENDING·version·owner를 재검증한다. 정상 경합은 실패로 세지 않고 격리 WARN은 커밋 후에만 남긴다. 조회 전과 반영 시의 작업 유형·operation 검증, 취소 원거래 ID 불일치의 REQUEST_MISMATCH 기록도 유지한다.

[RecoveryWorkerTest](../../../src/test/java/com/paymentlab/recovery/application/RecoveryWorkerTest.java)에서 바뀐 2a 단언 세 건은 아래 이유로 타당하다.

| 테스트 | 변경 이유 |
|---|---|
| alertIsLoggedOnceEvenWhenApplyKeepsRollingBack | 실패 백오프에 맞춰 재선점하고 3회째 격리한다. 장기 알림 1회와 alerted_at 보존은 유지한다. |
| expiredFailedTaskDoesNotStarveOtherDueTasks | 실패 작업의 lease 해제와 5초 재예약, 다른 작업의 정상 처리를 확인한다. |
| failureOfOneTaskDoesNotStopTheRun | 계획에 열거된 두 건 외에 조회 예외도 INQUIRY_EXCEPTION으로 기록·재예약하므로 기존 lease 유지 단언을 변경했다. |

## 검증 기록과 수정 후 확인

리뷰 시 기존 앱 테스트 **386건 통과**, 실패·오류·건너뜀 각 0건을 확인했다. `git diff --check 274b70c`도 통과했다. 별도로 실행한 M-1 임시 테스트는 **2건 모두 실패**했으며 기존 386건에 포함되지 않는다. 임시 테스트는 저장소에 없으므로 위 절차를 정식 테스트로 남긴다.

수정 후 대상 테스트와 앱 전체 회귀를 실행하고 신규 테스트를 포함한 결과를 보고한다.

```sh
./gradlew --offline :test --tests '*RecoveryParking*Test' --tests '*RecoveryWorkerTest' --tests '*PaymentServiceIntegrationTest' --tests '*CancelServiceIntegrationTest' --rerun-tasks
./gradlew --offline :test --rerun-tasks
git diff --check
```
