# Phase 2b Task 3 코드 리뷰 — 복구 작업자 처리기 분리

2026-12-19 · High 0건, Medium 0건, Low 2건 · **Task 3 완료 조건 충족, Task 4 진행 권장**

## Claude Code 작업 요청

커밋 `02f4522`를 [구현 계획 Task 3](../plans/2026-12-19-phase2b-cancel.md#L171)과 [설계 §5.5](../specs/2026-12-19-phase2b-cancel-design.md#L266)에 맞춰 검토한다. L-1은 지금 보완하거나 [Task 7](../plans/2026-12-19-phase2b-cancel.md#L375)에서 취소 처리기를 등록하기 전에 반영한다. L-2는 [Task 8의 미등록 유형 테스트](../plans/2026-12-19-phase2b-cancel.md#L441)에 검증 조건을 추가해도 된다. 두 항목 모두 Task 4 착수 조건은 아니다.

기존 승인 복구 동작과 테스트 단언을 유지한다. 이번 보완에서 Task 7의 취소 처리기나 Task 8의 실패 기록·격리를 앞당겨 구현하지 않는다. 완료 후 항목별 반영 내용, 이월한 경우 해당 Task와 이유, 실제 실행한 테스트 결과를 보고한다.

## Low

### L-1. 같은 작업 유형의 처리기가 중복 등록되면 기존 처리기를 덮어쓴다

[RecoveryWorker.java L26–34](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L26)

생성자가 처리기 목록을 순회하며 Map.put으로 등록한다. 현재 승인 처리기는 하나다. Task 7에서 취소 처리기가 실수로 INQUIRE_AUTHORIZATION을 반환하면 등록 순서에 따라 승인 작업을 취소 처리기가 맡거나 취소 처리기가 등록되지 않을 수 있다. Mock 조회는 미처리 기록을 생성할 수 있으므로 중복 등록을 기동 시점에 감지하는 편이 안전하다.

**수정 권고** — 생성자에서 중복 키를 허용하지 않는 불변 Map을 만든다. 예를 들어 필드의 HashMap 초기화를 제거하고 생성자에서 다음과 같이 할당한다.

```java
this.handlers = handlers.stream()
        .collect(Collectors.toUnmodifiableMap(
                RecoveryHandler::taskType, Function.identity()));
```

**검증** — 단위 테스트 `duplicateHandlerTaskTypeFailsFast`에서 같은 taskType을 반환하는 서로 다른 처리기 두 개로 RecoveryWorker를 생성하면 즉시 실패하는지 확인한다. 기존 단일 승인 처리기 구성에서는 앱 기동과 승인 복구가 그대로 성공해야 한다.

### L-2. 미등록 작업 유형에서 다음 작업으로 넘어가는 동작을 직접 검증하지 않는다

[RecoveryWorker.java L64–81](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L64)

현재 구현은 처리기가 없으면 ERROR를 기록하고 다음 작업으로 넘어간다. 이 분기는 Task 3 계획과 일치하지만 직접 검증하는 테스트가 없다.

**검증 권고** — 한 번의 실행에서 두 건 이상 처리할 수 있도록 설정하고, 먼저 선점될 작업 A의 task_type에 BOGUS를 넣는다. 뒤에 실행 가능한 정상 승인 작업 B를 준비한다.

- A에 대한 외부 조회는 0회이며 Payment·Leg·Attempt와 원장은 변경되지 않는다.
- 같은 실행에서 A를 다시 선점하지 않고 B를 정상 조회·반영한다. 조회 횟수는 요청 ID별로 확인한다.
- Task 3에서 테스트를 추가한다면 ERROR 로그와 기존 선점 후 상태를 확인한다.
- Task 8에서 반영한다면 `unknownTaskTypeCountsAsFailure`에 위 공통 조건을 추가한다. UNKNOWN_TASK_TYPE 실패 기록, 백오프 재예약과 상한 도달 시 PARKED 전이를 검증한다. 이때 Task 3의 임시 로그·lease 동작을 고정하는 단언은 두지 않는다.

## 리뷰에서 확인한 동작

- [RecoveryWorker](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L47)의 Propagation.NEVER와 한 건씩 선점하는 구조가 유지됐다. [승인 처리기](../../../src/main/java/com/paymentlab/recovery/application/AuthorizationInquiryHandler.java)는 트랜잭션 밖에서 조회하고 별도 빈인 [RecoveryApplier](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L66)에 반영을 위임한다. READ_COMMITTED와 Payment → Leg → Attempt → recovery_task 잠금 순서가 유지됐다.
- [RecoveryGuard](../../../src/main/java/com/paymentlab/recovery/application/RecoveryGuard.java)는 기존 폐기 검사 순서를 보존한다. version·owner 검사가 Attempt 상태 검사보다 앞에 있고, 승인 Payment·Leg의 허용 상태는 PROCESSING과 UNKNOWN이다.
- [RecoveryClaimer](../../../src/main/java/com/paymentlab/recovery/application/RecoveryClaimer.java#L84)는 flush 이후 version과 기존 조회 요청 값을 보존한다. 승인 작업의 originalExtTxId는 null이다. 작업자의 제네릭 run 메서드는 강제 형변환 없이 조회와 반영 결과 타입을 연결한다.
- 테스트 변경은 [RecoveryWorkerTest](../../../src/test/java/com/paymentlab/recovery/application/RecoveryWorkerTest.java)의 요청 접근자와 ClaimedTask 생성자 호출부에 한정됐다. 기존 단언의 삭제나 완화는 없었다.
- taskType과 operation의 조회 전 검사 및 반영 시 재검사, 실패 기록과 격리는 [Task 8](../plans/2026-12-19-phase2b-cancel.md#L415) 범위다.

## 검증 기록

리뷰 시점에 앱 전체 테스트 258건이 통과했다. 실패·오류·건너뜀은 각각 0건이었다. Phase 2a 기록과 테스트 수가 같았고 커밋의 공백 검사도 통과했다.

```sh
./gradlew --offline :test --rerun-tasks
git diff --check 02f4522^ 02f4522
```

보완 후에는 추가한 테스트와 앱 전체 테스트를 실행하고 변경분에 대해 `git diff --check`를 확인한다. 258건은 리뷰 시점의 기준값이므로 신규 테스트를 추가하면 총 건수가 늘어날 수 있다.
