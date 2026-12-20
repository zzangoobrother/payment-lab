# Phase 2b Task 6 코드 리뷰 — 카드 전액 취소 API와 TX1·TX2

2026-12-19 · High 0건, Medium 1건, Low 3건 · **M-1 수정 후 Task 7 진행 권장**

## Claude Code 작업 요청

커밋 `f535964`, `af0c25a`를 [구현 계획 Task 6](../plans/2026-12-19-phase2b-cancel.md#L307)과 [취소 설계 §5.3](../specs/2026-12-19-phase2b-cancel-design.md#L187)에 대조한다. M-1은 먼저 기존 코드에서 실패하는 테스트를 작성하고 수정 후 통과를 확인한다. L-1과 L-2는 이번에 테스트를 보강하고, L-3은 Task 7과 함께 처리해도 된다. 완료 후 항목별 변경 내용, 미반영 사유, 실행한 테스트와 결과를 보고한다.

## Medium

### M-1. 다른 키로 들어온 취소 요청의 응답이 Payment 잠금 이후에 달라진다

[CancelPreparation.java L72–80](../../../src/main/java/com/paymentlab/payment/application/CancelPreparation.java#L72) · [PreparedCancel.java](../../../src/main/java/com/paymentlab/payment/application/PreparedCancel.java) · [CancelService.java L55–57](../../../src/main/java/com/paymentlab/payment/application/CancelService.java#L55) · [설계의 동시 취소 보장 범위](../specs/2026-12-19-phase2b-cancel-design.md#L219)

TX1이 새 키로 CANCELING 또는 CANCELED를 확인하면 멱등 행을 저장하고 두 경우 모두 같은 형태의 PreparedCancel을 반환한다. 기존 키 재생도 같은 형태다. CancelService는 이 세 경우에 모두 TX1 커밋 후 query.view()로 응답을 결정한다. 이 사이 첫 요청이 완료되면 두 번째 요청의 HTTP 상태와 본문이 잠금 시점의 판정에서 달라진다. 이 문제는 응답 계약에 영향을 주며 중복 취소나 원장 중복은 발견되지 않았다.

**재현 순서**

1. 같은 PAID 결제에 서로 다른 키 A와 B를 준비한다. A가 TX1을 커밋한 뒤 결제사 호출에서 대기하도록 한다.
2. B가 Payment 잠금 아래 CANCELING을 읽고 멱등 행을 커밋한다. B가 응답용 조회를 실행하기 직전에 멈춘다.
3. A를 재개해 TX2 커밋과 응답까지 완료한다. 거절과 성공을 각각 실행한다.
4. B를 재개해 응답 종류와 Payment·Leg 상태를 함께 검증한다.

| A의 TX2 결과 | 현재 코드에서 예상되는 B 응답 | B의 기대 응답 |
|---|---|---|
| 거절 후 PAID 복귀 | 422 CANCEL_REJECTED | 202, Payment·Leg 모두 CANCELING |
| 성공 후 CANCELED 확정 | 200 CANCELED | 202, Payment·Leg 모두 CANCELING |

[기존 동시 호출 테스트](../../../src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java#L302)는 B가 응답한 뒤 A를 재개한다. 위 순서는 코드 검토로 확인했으며 리뷰 시점에 별도 재현 테스트를 실행하지 않았다.

**수정 권고** — TX1 결과에서 아래 세 경로를 구분한다.

- 직접 취소를 시작한 요청은 기존처럼 자신의 TX2가 반영한 결과를 우선한다. [거절 응답 보존 테스트](../../../src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java#L443)를 유지한다.
- 새 키로 이미 CANCELING 또는 CANCELED인 결제를 만났다면 Payment 잠금을 보유한 TX1에서 PaymentView와 응답 종류를 함께 확보한다. 각각 202와 200을 반환한다. 응답 종류만 고정하면 202 본문에 CANCELED가 표시될 수 있다.
- [같은 키 재생](../specs/2026-12-19-phase2b-cancel-design.md#L212)은 현재 상태를 조회한다. PAID면 422, CANCELING이면 202, CANCELED면 200이다. 유일 제약 충돌 후 재조회도 이 규칙을 따른다.

**검증** — concurrentCancelKeeps202WhenFirstRejectsBeforeSecondView와 concurrentCancelKeeps202WhenFirstSucceedsBeforeSecondView를 추가한다. 시간 지연 대신 래치로 순서를 제어한다. 수정 후 TX1 안에서 조회한다면 잠금을 쥔 채 A의 TX2를 기다리지 않도록 B의 대기 지점을 prepare의 트랜잭션 프록시가 반환한 직후로 잡는다. 두 경우 모두 취소 Attempt와 결제사 호출은 각각 1건이다. B의 키를 다시 보내면 A의 최종 결과에 따라 422 또는 200인지 확인한다.

## Low

### L-1. 동일 멱등 키의 동시 충돌과 롤백을 검증한다

[IdempotentPrepare.java](../../../src/main/java/com/paymentlab/payment/application/IdempotentPrepare.java) · [CancelServiceIntegrationTest.java L262–298](../../../src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java#L262) · [승인 충돌 테스트](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L331)

순차 재생 테스트에 더해 두 TX1이 모두 멱등 행 부재를 확인한 뒤 저장을 시도하도록 동기화한다. 실제 DB 유일 제약 충돌과 롤백 후 findExisting 재조회를 거쳤는지 확인한다.

- 동일 키·동일 결제라면 멱등 행, 취소 Attempt, 결제사 취소 호출이 각각 1건이어야 한다.
- 동일 channel에서 동일 키·서로 다른 결제라면 한쪽만 취소하고 다른 쪽은 409 IDEMPOTENCY_KEY_REUSED를 받는다. 충돌한 결제는 PAID, Leg는 APPROVED를 유지하며 취소 Attempt·취소 복구 작업·CANCEL 원장이 남지 않아야 한다.

### L-2. 금액 불일치 시 예약 시각과 커밋 후 로그를 검증한다

[CancelServiceIntegrationTest.java L181–200](../../../src/test/java/com/paymentlab/payment/application/CancelServiceIntegrationTest.java#L181) · [CancelCompletion.java](../../../src/main/java/com/paymentlab/payment/application/CancelCompletion.java)

Canceled와 Rejected의 금액 불일치 모두에서 아래 조건을 확인한다.

- 고정 시계 기준으로 Attempt의 next_check_at과 작업의 next_run_at이 모두 now + 5초다.
- 커밋된 시도마다 WARN이 한 번 남는다. 해당 경고 메시지만 추려 요청·응답 금액, 외부 거래 ID, 거절 코드가 없는지 검사한다. ID와 혼동하기 쉬운 짧은 숫자는 테스트 금액으로 피한다.
- afterCommit 콜백을 등록한 뒤 트랜잭션을 롤백하면 해당 WARN이 남지 않는다. applyResult 호출 전 예외를 주입하면 콜백 동작을 검증할 수 없다.

### L-3. 승인 결제사와 원거래 ID를 한 번에 조회한다

[CancelPreparation.java L107–110](../../../src/main/java/com/paymentlab/payment/application/CancelPreparation.java#L107) · [PaymentAttemptRepository.java](../../../src/main/java/com/paymentlab/payment/infrastructure/PaymentAttemptRepository.java)

현재 동일한 AUTHORIZE 원장과 Attempt를 두 번 JOIN해 provider와 extTxId를 각각 읽는다. 승인 Attempt는 확정 후 바뀌지 않으므로 정합성 문제는 없다. Payment·Leg 잠금 중 쿼리 수를 줄이기 위해 두 필드를 담는 AuthorizationReference projection으로 통합하는 방안을 권장한다. Task 7의 취소 조회에서도 재사용할 수 있다. 거절 후 재시도에서도 최초 승인 Attempt의 두 값이 전달되는지 검증한다.

## 유지할 동작과 검증 기록

- TX1의 채널 스칼라 조회와 Payment 잠금 시 최초 엔티티 로딩을 유지한다. 결제사 호출은 TX 밖에서 수행한다.
- TX2의 Payment → Leg → Attempt → 작업 잠금 순서, 소속·operation·활성 시도 검사, 금액 불일치 시 UNKNOWN 전이를 유지한다.
- 취소 조회 작업자 구현은 Task 7, PARKED 처리는 Task 8 범위다.

리뷰 시점에 앱 전체 테스트 **336건 통과**, 실패·오류·건너뜀 각 0건을 확인했다. `git diff --check c53033b`도 통과했다. 위 신규 테스트는 이 집계에 포함되지 않는다.

수정 후 아래 명령으로 대상 테스트와 앱 전체 회귀를 확인한다.

```sh
./gradlew --offline :test --tests '*CancelServiceIntegrationTest' --tests '*PaymentApiTest' --rerun-tasks
./gradlew --offline :test --rerun-tasks
git diff --check
```
