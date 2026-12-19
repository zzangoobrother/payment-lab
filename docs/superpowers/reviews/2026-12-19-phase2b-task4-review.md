# Phase 2b Task 4 코드 리뷰 — V4 스키마와 취소·격리 도메인

2026-12-19 · High 0건, Medium 0건, Low 4건 · **Task 4 완료 조건 충족, Task 5 진행 권장**

## Claude Code 작업 요청

커밋 `992e233`, `8ab770b`, `d2167c7`의 변경분을 [구현 계획 Task 4](../plans/2026-12-19-phase2b-cancel.md#L195)와 [취소 설계](../specs/2026-12-19-phase2b-cancel-design.md) §5.2~5.7에 대조한다. 아래 네 항목을 검토하고 타당한 변경을 **Task 4 코드·주석·테스트에 반영**한다. L-1과 L-2를 우선 권장한다. 네 항목 모두 Task 5 착수 조건은 아니다.

이번 보완 범위에는 Task 5의 HTTP 어댑터 구현이나 기존 Flyway 마이그레이션 변경이 필요하지 않다. 완료 후 항목별 수정 내용, 미반영 사유, 실제 실행한 검증과 남은 제약을 보고한다.

## Low

### L-1. 취소 시도 번호가 0이나 음수여도 Attempt가 생성된다

[PaymentAttempt.java L115–120](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L115) · [설계 §5.2](../specs/2026-12-19-phase2b-cancel-design.md#L173)

cancelSending은 양수 금액을 검사하지만 attemptNo를 그대로 생성자에 전달한다. [V2의 유일 제약](../../../src/main/resources/db/migration/V2__payment_core.sql#L65)은 Leg·operation별 번호 중복만 막는다. Task 6에서 이전 최댓값에 1을 더할 예정이므로 정상 흐름에서 발생할 가능성은 낮지만, 도메인에서 1부터 시작한다는 규칙을 지키도록 한다.

**수정 권고** — cancelSending에서 attemptNo가 1 미만이면 IllegalArgumentException을 던진다. 이전 시도와의 연속성 확인은 기존 계획대로 Task 6에서 처리한다.

**검증** — [PaymentAttemptTest](../../../src/test/java/com/paymentlab/payment/domain/PaymentAttemptTest.java)에 cancelSendingRejectsNonPositiveAttemptNo를 추가한다. 0과 음수는 거부하고 1과 2는 전달한 번호 그대로 생성되는지 확인한다.

### L-2. completeFromParked 주석이 운영자에게 직접 확정 권한이 있다고 설명한다

[RecoveryTask.java L196–206](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L196) · [설계 §5.3](../specs/2026-12-19-phase2b-cancel-design.md#L240)

현재 주석은 운영자가 외부 사실을 확인해 격리 작업을 직접 완료한다고 설명한다. 설계상 PARKED → DONE은 늦게 도착한 TX2가 유효한 확정 결과를 반영하는 경로다. 운영자는 retryNow로 PARKED → PENDING 재예약만 할 수 있다.

**수정 권고** — 메서드 동작은 유지하고 Javadoc을 다음 취지로 고친다.

```java
/**
 * 격리 이후 늦게 도착한 TX2가 유효한 확정 결과를 반영할 때 작업을 완료한다.
 * 격리 이력(parked_at, last_failure)은 유지한다.
 * 운영자 재시도는 retryNow를 사용한다.
 */
```

**검증** — [RecoveryTaskTest](../../../src/test/java/com/paymentlab/recovery/domain/RecoveryTaskTest.java#L322)의 격리 이력 보존과 운영 재예약 단언을 유지한다. 운영자 직접 확정 경로를 추가하지 않는다.

### L-3. 승인 근거 검사에서 Attempt의 operation을 생략한다

[Payment.java L111–129](../../../src/main/java/com/paymentlab/payment/domain/Payment.java#L111) · [PaymentEntry.java](../../../src/main/java/com/paymentlab/payment/domain/PaymentEntry.java)

markPaid는 공통 검사 requireLedgerEvidence에 attemptOperation으로 null을 넘겨 검사를 건너뛴다. markCanceled는 CANCEL을 명시한다. 후속 커밋에서 PaymentEntry.authorized가 이미 승인 Attempt만 허용하므로 정상 원장 생성 경로는 보호된다. 이번 권고는 Payment 자체에서도 같은 규칙을 확인하기 위한 것이다.

**수정 권고** — markPaid에서 PaymentAttempt.AUTHORIZE를 전달하고 공통 검사의 null 분기를 제거한다. 현재 operation과 action이 두 경로에서 각각 같으므로 인자 하나로 합쳐도 된다. 기존 소속·활성 시도·성공 상태·원장 참조·금액 검사는 유지한다.

**검증** — [PaymentTest](../../../src/test/java/com/paymentlab/payment/domain/PaymentTest.java)에서 승인 근거를 구성한 뒤 테스트 픽스처로 Attempt의 operation만 CANCEL로 바꿔 markPaid를 호출한다. operation 검사에서 거부되고 Payment 상태와 updatedAt이 유지되는지 확인한다. sourceRef 불일치로도 예외가 날 수 있으므로 거부 사유까지 구분한다. 정상 승인·취소 및 기존 조건별 거부 테스트도 유지한다.

### L-4. V4 전용 마이그레이션 테스트가 최신 버전까지 적용한다

[V4MigrationTest.java L42–59](../../../src/test/java/com/paymentlab/recovery/infrastructure/V4MigrationTest.java#L42)

withMigratedDb는 V3까지 적용하고 기존 데이터를 준비한 뒤 flyway(url, null).migrate()를 호출한다. 현재 최신 버전은 V4이므로 통과하지만 V5 이후에는 후속 변경이 V4 검증 결과에 영향을 줄 수 있다.

**수정 권고** — 두 번째 호출을 `flyway(url, "4").migrate();`로 고정한다. 전체 통합 테스트는 기존대로 최신 스키마에서 실행한다.

**검증** — V3 기존 작업의 기본값과 데이터 보존, 감사 로그 저장, Leg별 action 유일성, PARKED 시각 제약을 검증하는 V4MigrationTest 3건이 모두 통과해야 한다.

## 유지할 동작

- [V4 스키마](../../../src/main/resources/db/migration/V4__cancel_and_parking.sql)는 PARKED에 parked_at을 요구하며 DONE의 격리 이력 보존을 허용한다.
- Leg별 action 유일 제약과 source_ref 유일 제약을 함께 유지한다. 승인 참조는 `provider:extTxId`, 취소 참조는 `CANCEL:provider:extTxId` 형식이다. [결제사 이름 검증](../../../src/main/java/com/paymentlab/gateway/adapter/GatewayProperties.java)은 콜론과 예약어 CANCEL을 거부한다.
- complete와 reschedule은 연속 반영 실패 횟수를 초기화하고 scheduleAfterUnknown은 유지한다. completeFromParked는 실패 횟수를 초기화하고 parked_at과 last_failure를 보존한다.
- retryNow는 PENDING의 next_run_at이 이미 now이면 변경 없이 changed=false를 반환한다. 유효한 lease가 있거나 DONE이면 재시도를 거부한다.

## 검증 기록과 수정 후 확인

리뷰 시점에 앱 전체 테스트 **290건 통과**, 실패·오류·건너뜀 각 0건을 확인했다. V4MigrationTest 3건이 포함된 수치다. `git diff --check 80b8087 d2167c7`도 통과했다.

보완 후 아래 명령으로 대상 테스트와 앱 전체 회귀를 확인한다. 신규 테스트를 추가하면 전체 건수는 늘어날 수 있다.

```sh
./gradlew --offline :test --tests '*PaymentAttemptTest' --tests '*PaymentTest' --tests '*RecoveryTaskTest' --tests '*V4MigrationTest'
./gradlew --offline :test --rerun-tasks
git diff --check
```
