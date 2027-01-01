# Phase 6b 금액 확정본과 부분 취소 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 품목을 골라 취소해도 카드, 포인트, 정산 금액이 1원도 틀리지 않게 하고, 동시 요청·응답 유실·강제 종료에서도 그런지 수치로 증명한다.

**Architecture:** 결제 TX1에서 품목별 배분액을 확정본으로 저장하고, 모든 고객 취소를 취소 건(`payment_cancel`)으로 남긴다. 한 결제에서 진행 중인 취소는 하나뿐이며, 취소 확정은 TX2와 복구가 같은 코드를 쓴다. 정산은 "취소 원장이 있다"를 "전액 취소됐다"로 바꿔 판정한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, JPA와 JdbcTemplate, Flyway, MySQL 9.7, JUnit 6, AssertJ, Mockito, Testcontainers. 측정 도구는 Python 3 표준 라이브러리와 Docker Compose.

**Spec:** `docs/superpowers/specs/2027-01-01-phase6b-partial-cancel-design.md`(이하 "설계"). 각 Task는 표시한 절을 함께 읽는다. `C-n`은 설계 6.1의 번호다.

## Global Constraints

- 외부 호출은 트랜잭션 밖에서 한다. 잠금 순서는 Payment → CARD Leg → Attempt → 복구 작업 → POINT Leg → 포인트 예약 → 계정 → Lot(ID 순)이다. 취소 건과 품목은 Payment 잠금 아래에서만 바꾼다.
- 한 결제에서 진행 중인 취소는 최대 1건이다. 부분 취소 뒤 결제 상태는 `PAID`를 유지한다.
- 보상 취소(`RECOVERING`)는 취소 건을 만들지 않고 카드 전액을 취소한다.
- 품목이 없는 주문의 결제, 전액 취소, 정산 결과는 지금과 같다. 거절되거나 미처리로 닫힌 키의 재생이 항상 422가 되는 것만 바꾼다.
- 적용된 마이그레이션은 고치지 않는다. 앱은 `V15__partial_cancel.sql`, 모의 결제사는 `V5__partial_cancel.sql` 하나씩이다. 새 실행 의존성을 넣지 않는다.
- **기존 테스트 수정 원칙:** 기대값을 바꿔도 되는 것은 설계 5.9의 표뿐이다. 생성자·메서드 인자를 맞추는 것은 된다. 그 밖의 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 로그와 오류 메시지에 금액과 외부 거래 ID를 넣지 않는다.
- 저장소는 공개되어 있다. 회사 이름, 지원 관련 내용, 개인 경로, 비밀값을 넣지 않는다.
- 측정값, 계산값, 추정을 구분해 적는다. 기준을 못 채우면 기준을 바꾸지 말고 수치와 함께 보고한다. 측정하는 동안 빌드나 테스트를 돌리지 않는다. 개발용 compose를 건드리지 않는다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로, Task 4·5·6의 끝에서 전체를 한 번 돌린다.

  ```bash
  # <scratchpad>/heap.init.gradle.kts : allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
  caffeinate -is ./gradlew --offline --parallel -I <scratchpad>/heap.init.gradle.kts :mock-gateway:test --rerun :test --rerun
  ```

  약 7분 걸리므로 백그라운드로 돌린다. 실행 뒤 두 모듈의 `build/test-results/test/*.xml`에서 `tests`·`failures`·`errors`·`skipped`를 합해 적는다. 시작 기준은 2,041건(앱 1,889, mock 152) 실패 0이다.
- 주석·커밋·문서는 한국어, 이름은 영어. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`을 붙인다. 작업은 `feature/phase6b-partial-cancel` 브랜치에서 한다.

## Review Focus

설계가 직접 묻지 않지만 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 취소 본문으로 `null`, `{}`, 모르는 필드만 보냄: 전체 취소로 해석하지 않고 400이다. 0바이트일 때만 "본문 없음"이다. (Task 5)
2. 취소하는 사이 회원이 포인트를 새로 쓰거나 적립함: 복원이 그 변화를 덮어쓰지 않고 잔액, 적립분, 원장이 맞는다. (Task 4)
3. 결제가 실패한 뒤 품목 가격이 바뀐 같은 주문으로 다시 결제함: 새 결제는 새 가격의 확정본을 쓰고 옛 확정본은 그대로다. (Task 3)
4. 보상 취소로 끝난 결제가 있는 DB에 V15를 적용함: 그 CARD Leg의 누적액도 채워진다(Task 2). 취소 건이 없는 그 취소 원장도 정산에서 전액 취소로 판정한다(Task 6).
5. 부분 취소한 주문에 새 결제를 시도함: 남은 승인액이 있으므로 409 `ORDER_ALREADY_HAS_ACTIVE_PAYMENT`다. (Task 5)

## File Structure

앱 경로는 `src/main/java/com/paymentlab/`, 테스트는 `src/test/java/com/paymentlab/`이다.

| 파일 | 책임 | Task |
|---|---|---|
| `mock-gateway/…/CancellationStore.java`, `AcquisitionStore.java`, `V5__partial_cancel.sql` | 성공한 취소의 합으로 판정 | 1 |
| `src/main/resources/db/migration/V15__partial_cancel.sql` | 설계 5.1의 표와 제약, 전환 | 2 |
| `payment/domain/PaymentLeg.java`, `settlement/infrastructure/CardLedgerReader.java`·`AuthorizationFactsReader.java`, `shared/logging/SqlFailureSummary.java` | 누적액 열, 바뀐 인덱스 이름, 새 제약 이름 | 2 |
| `payment/domain/QuoteAllocator.java`·`QuoteItem.java`·`QuoteLine.java` (새) | 배분 계산. DB를 모른다 | 3 |
| `payment/domain/PaymentQuote.java`·`PaymentQuoteLine.java`, `payment/infrastructure/PaymentQuoteRepository.java`·`PaymentQuoteLineRepository.java`, `payment/application/QuoteRecorder.java`, `order/OrderItemReader.java` (새) | 확정본 저장과 조회 | 3 |
| `payment/domain/PaymentCancel.java`·`PaymentCancelItem.java`·`CancelStatus.java`·`CancelLedger.java` (새)와 저장소 | 취소 건, 확정 근거 | 4 |
| `payment/application/CancelFinalizer.java` (새) | 취소 확정의 공통 부분. TX1(카드 몫 0), TX2, 복구가 함께 쓴다 | 4 |
| `point/domain/RestoreAllocator.java`·`PointRestoreLot.java` (새), `point/application/PointReservationService.java` | 적립분별 부분 복원 | 4 |
| `payment/domain/CancelPlanner.java` (새) | 설계 5.3의 판정 표. DB를 모른다 | 5 |
| `payment/api/CancelRequest.java`, `payment/application/ItemView.java` (새), `PaymentController`, `CancelPreparation`, `PaymentQuery`, `PaymentView`, `LegView`, `PayloadHasher` | 품목 취소 요청과 응답 | 5 |
| `settlement/…` (`CardLedgerReader`, `AcquisitionRequestCreator`, `AcquisitionSubmitter`, `AcquisitionFacts`, `AcquisitionFactsReader`, `AcquisitionRules`) | 전액 취소 판정 | 6 |
| `bench/payment/cancel_kill.py` (새), `bench.py`, `compose.yml`, `test_bench.py`, `README.md`, `bench/settlement/seed.py` | 강제 종료 실험, 시드의 누적액 | 7 |
| `docs/performance/phase6b-partial-cancel.md` (새) | 조건과 결과 | 8 |
| `docs/adr/0012-one-cancel-at-a-time.md` (새), `docs/adr/README.md`, `docs/spec/decisions.md`, `docs/operations.md`, `docs/test-report.md`, `README.md` | 결정과 안내 | 9 |

---

### Task 1: 모의 결제사의 부분 취소

설계 5.6.

**Files:**
- Create: `mock-gateway/src/main/resources/db/migration/V5__partial_cancel.sql`
- Modify: `mock-gateway/src/main/java/com/mockpg/CancellationStore.java`, `AcquisitionStore.java`
- Test: `mock-gateway/src/test/java/com/mockpg/CancellationControllerTest.java`(197, 483~488행의 기대값 변경 포함), `CancellationInquiryControllerTest.java`(144행 포함), `AcquisitionControllerTest.java`, `MockMigrationTest.java`

**Interfaces:**
- Produces: HTTP 계약의 모양은 그대로다. 거절 코드 `AMOUNT_NOT_FULL`이 없어지고 `AMOUNT_EXCEEDED`가 생긴다.

- [ ] **Step 1: 실패하는 테스트를 쓴다.** 승인 금액은 1,000원이다.

| 테스트 | 기대 |
|---|---|
| `partialCancelsAccumulateUpToOriginal` | 400 → 600 순서로 둘 다 `CANCELED`, 거래 ID가 서로 다르다 |
| `cancelBeyondRemainingIsConflict` | 400 성공 뒤 700은 409 `ALREADY_CANCELED`, 그 요청의 조회는 `CONFLICT`, 이어서 600은 성공 |
| `cancelBeyondOriginalIsRejected` | 첫 취소 1,001은 `REJECTED`, `AMOUNT_EXCEEDED`, `amount` 1001 |
| `expiredUnrecordedCancelAfterPartialIsNotFoundFinal` | 400 성공 뒤, 기록 없는 요청을 기한이 지나 조회하면 `NOT_FOUND_FINAL` |
| `expiredUnrecordedCancelAfterFullIsConflict` | 400과 600 성공 뒤 같은 조회는 `CONFLICT` |
| `heldCancelDoesNotCountUntilReleased` | 400을 `HOLD`, 이어서 700 성공, `release`하면 409 쪽 판정(`CONFLICTED`) |
| `concurrentPartialCancelsNeverExceedOriginal` | 300원 취소 10건 동시 → `CANCELED` 3건, 합 900 |
| `purchaseAfterPartialCancelIsAccepted` | 부분 취소 뒤 매입 1,000원은 `ACCEPTED`, 전액 취소 뒤는 `REJECTED`(`ALREADY_CANCELED`) |
| `eachPartialCancelIsRefundedOnce` | 매입 뒤 400과 600의 환불이 각각 `ACCEPTED`, 같은 취소의 두 번째 환불은 `ALREADY_REFUNDED` |

Run: `./gradlew --offline :mock-gateway:test --tests '*CancellationControllerTest' --tests '*CancellationInquiryControllerTest' --tests '*AcquisitionControllerTest'`
Expected: 새 테스트가 실패한다.

- [ ] **Step 2: V5를 쓴다.** `uk_mock_cancellation_canceled_original`을 지우고 생성 열 `canceled_original_ext_tx_id`를 지운다. `idx_mock_cancellation_original`은 남긴다.

- [ ] **Step 3: 판정을 바꾼다.** `hasOtherCanceled`를 `long canceledSum(String originalExtTxId, String exceptRequestId)`로 바꾼다. 설계 5.6의 표 순서를 `decide`와 `release`가 함께 쓰게 한다. `inquire`의 tombstone 판정은 원거래가 있고 남은 금액이 0일 때만 `CONFLICTED`다. `AcquisitionStore.judgePurchase`는 성공한 취소의 합이 승인 금액과 같을 때만 `ALREADY_CANCELED`다.

- [ ] **Step 4: 기존 기대값을 고친다.** `AMOUNT_NOT_FULL`을 기대하던 세 곳은 승인 금액을 넘는 요청과 `AMOUNT_EXCEEDED`로 바꾼다. 다른 기대값은 바꾸지 않는다.

Run: `./gradlew --offline :mock-gateway:test --rerun`
Expected: 모두 통과

- [ ] **Step 5: 커밋** `feat: 모의 결제사가 한 승인의 부분 취소를 여러 건 받는다`

---

### Task 2: 스키마와 누적 취소액

설계 5.1, 5.7의 마지막 항목. 이 Task가 끝나도 API의 동작은 그대로다.

**Files:**
- Create: `src/main/resources/db/migration/V15__partial_cancel.sql`
- Modify: `payment/domain/PaymentLeg.java`, `payment/domain/PaymentEntry.java`, `shared/idempotency/IdempotencyRequest.java`, `settlement/infrastructure/CardLedgerReader.java`·`AuthorizationFactsReader.java`, `shared/logging/SqlFailureSummary.java`, `payment/infrastructure/PaymentEntryRepository.java`
- Test: `payment/infrastructure/V15MigrationTest.java`(새, `V4MigrationTest`의 방식), `payment/infrastructure/SchemaConstraintTest.java`, `support/IntegrationTest.java`(삭제 순서), `BatchPlanTest`, `SqlFailureSummaryTest`

**Interfaces:**
- Produces:
  - 표와 열은 설계 5.1 그대로다. 이름을 정한 제약: `uk_payment_entry_leg_action_cancel (leg_id, action, cancel_key)`, `chk_payment_entry_authorize_cancel`, `uk_payment_cancel_open (open_payment_id)`, `uk_payment_cancel_attempt (attempt_id)`, `uk_payment_cancel_item_completed (completed_line_id)`, `chk_payment_leg_canceled_amount`, `chk_point_reservation_lot_restored`, `uk_point_restore_lot (cancel_id, reservation_lot_id)`, `uk_order_item_ref (order_id, item_ref)`, `uk_payment_quote_payment (payment_id)`, `uk_payment_quote_line_ref (quote_id, item_ref)`.
  - `payment_cancel.status`는 `IN_PROGRESS`, `COMPLETED`, `REJECTED`, `NOT_PROCESSED`. `completed_at`은 `IN_PROGRESS`일 때만 NULL이다.
  - `PaymentLeg.canceledAmount(): Money`. 전액 취소와 보상 취소가 확정되면 Leg 금액과 같다.
  - `PaymentEntry.cancelId(): Long`, `IdempotencyRequest.paymentCancelId(): Long`(둘 다 이 Task에서는 항상 NULL).
  - `PaymentEntryRepository.findAuthorization(long legId): Optional<PaymentEntry>`. `findByLegIdAndAction`은 취소가 여러 건이면 예외가 나므로 없애고, `AUTHORIZE`를 찾던 호출을 모두 이것으로 바꾼다.

- [ ] **Step 1: 실패하는 마이그레이션 테스트를 쓴다(C-16).** V14까지 적용한 새 DB에 행을 넣고 V15를 적용한다.

| 테스트 | 기대 |
|---|---|
| `cancelingPaymentBlocksMigration` | `CANCELING` 결제가 있으면 실패한다. `payment_leg.canceled_amount` 열도 `payment_cancel` 표도 생기지 않는다. 그 결제를 `CANCELED`로 바꾸고 `repair` 뒤 다시 적용하면 성공한다 |
| `recoveringPaymentDoesNotBlock` | `RECOVERING` 결제는 막지 않는다 |
| `canceledLegsAreBackfilled` | 고객 취소와 보상 취소로 끝난 Leg는 `canceled_amount = amount`, 승인만 된 Leg는 0 |
| `restoredReservationsAreBackfilled` | `RESTORED` 예약의 적립분은 `restored_amount = amount`, `CONFIRMED`는 0 |
| `existingEntriesKeepUniqueness` | 취소 건 없는 `CANCEL` 원장을 같은 Leg에 하나 더 넣으면 `uk_payment_entry_leg_action_cancel` 위반 |

`SchemaConstraintTest`에는 C-13을 넣는다. 설계 5.1 "DB가 막는 것" 표의 각 줄을 SQL로 만들고 그 제약 이름으로 거부되는지 본다.

Run: `./gradlew --offline :test --tests '*V15MigrationTest' --tests '*SchemaConstraintTest'`
Expected: V15가 없어 실패한다.

- [ ] **Step 2: V15를 쓴다.** 첫 두 문장은 V10의 방식이다. 결과를 정하는 부분만 적는다.

```sql
-- 진행 중인 고객 취소에는 취소 건이 없다. 남아 있으면 여기서 실패해 아무것도 바뀌지 않는다
ALTER TABLE payment ADD CONSTRAINT chk_payment_v15_no_canceling CHECK (status <> 'CANCELING');
ALTER TABLE payment DROP CHECK chk_payment_v15_no_canceling;

-- payment_cancel
open_payment_id BIGINT GENERATED ALWAYS AS (CASE WHEN status = 'IN_PROGRESS' THEN payment_id END) STORED

-- payment_entry. 새 유일 제약을 먼저 만들고 옛것을 지운다(leg_id FK가 쓸 인덱스가 끊기지 않게)
cancel_key BIGINT GENERATED ALWAYS AS (IFNULL(cancel_id, 0)) STORED
```

이 형태를 MySQL 9.7이 거부하면 `VIRTUAL`로 바꿔 본다. 둘 다 안 되면 멈추고 보고한다.

- [ ] **Step 3: 코드를 스키마에 맞춘다.**
  - `PaymentLeg.markCanceled()`와 `cancelPoint()`가 `canceledAmount`를 Leg 금액으로 채운다.
  - 정산의 `FORCE INDEX`와 힌트를 새 인덱스 이름으로 바꾼다. 승인 원장을 찾는 조인에는 `auth.cancel_key = 0`을 더해 `eq_ref`를 지킨다.
  - `IntegrationTest`의 삭제 순서에 새 표를 넣는다: `point_restore_lot`은 `point_reservation_lot` 앞, `idempotency_request`와 `payment_entry`는 `payment_cancel_item`, `payment_cancel` 앞, `payment_cancel`은 `payment_attempt` 앞, `payment_quote_line`, `payment_quote`는 `payment` 앞, `order_item`은 `orders` 앞.
  - `SqlFailureSummary.ALLOWED_CONSTRAINTS`에 새 제약 이름을 넣고 옛 이름을 뺀다.

Run: `./gradlew --offline :test --tests '*V15MigrationTest' --tests '*SchemaConstraintTest' --tests '*BatchPlanTest' --tests '*SqlFailureSummaryTest' --tests 'com.paymentlab.payment.*' --tests 'com.paymentlab.recovery.*' --tests 'com.paymentlab.settlement.*'`
Expected: 모두 통과. `BatchPlanTest`는 인덱스 이름과 키 길이만 바뀐다. 접근 방식(`eq_ref`, `range`)이나 읽는 표의 순서가 나빠지면 기대값을 고치지 말고 쿼리를 고친다.

- [ ] **Step 4: 커밋** `feat: 부분 취소를 담을 스키마와 누적 취소액을 더한다`

---

### Task 3: 금액 확정본

설계 5.2.

**Files:**
- Create: 파일 표의 Task 3
- Modify: `order/OrderStub.java`(`couponDiscount()`), `payment/application/PaymentPreparation.java`
- Test: `payment/domain/QuoteAllocatorTest.java`, `payment/QuotePaymentTest.java`(새), `support/TestOrders.java`

**Interfaces:**
- Produces:
  - `record QuoteItem(String itemRef, Money listAmount, Money productDiscount)`
  - `record QuoteLine(String itemRef, Money listAmount, Money productDiscount, Money couponDiscount, Money pointAmount, Money cardAmount)`
  - `QuoteAllocator.allocate(List<QuoteItem> items, Money coupon, Money point): List<QuoteLine>`. 결과는 `itemRef`의 UTF-8 바이트 순이다. 쿠폰이 할인 후 금액의 합보다 크거나 포인트가 낼 금액의 합보다 크면 `IllegalArgumentException`.
  - `QuoteRecorder.record(Payment payment, OrderStub order, Money pointAmount, Instant now)`. 품목이 없으면 아무것도 하지 않는다. 주문 금액과 맞지 않으면 `PaymentException(AMOUNT_MISMATCH)`.
  - `PaymentQuoteLineRepository.findByPaymentId(long paymentId): List<PaymentQuoteLine>`(`itemRef` 순, 없으면 빈 목록).
  - 테스트 도우미 `TestOrders.createWithItems(String orderRef, Channel channel, long coupon, QuoteItem... items)`. 주문 금액은 품목과 쿠폰으로 계산한다.

- [ ] **Step 1: 배분의 실패하는 테스트를 쓴다.**

```java
/** 설계 5.2의 예시(C-1). */
@Test
void splitsCouponAndPointsByPayableAmount() {
    List<QuoteLine> lines = QuoteAllocator.allocate(
            List.of(item("A", 60_000, 6_000), item("B", 40_000, 4_000)), won(5_000), won(20_000));

    assertThat(lines).containsExactly(
            line("A", 60_000, 6_000, 3_000, 12_000, 39_000),
            line("B", 40_000, 4_000, 2_000, 8_000, 26_000));
}

/** 1원을 셋으로 나누면 나머지가 모두 같으므로 itemRef가 가장 앞선 품목이 받는다. */
@Test
void leftoverGoesToSmallestRefWhenRemaindersTie() {
    List<QuoteLine> lines = QuoteAllocator.allocate(
            List.of(item("c", 10, 0), item("B", 10, 0), item("a", 10, 0)), won(1), won(0));

    assertThat(lines).extracting(QuoteLine::itemRef).containsExactly("B", "a", "c");
    assertThat(lines).extracting(l -> l.couponDiscount().value()).containsExactly(1L, 0L, 0L);
}
```

  나머지: 나머지가 큰 품목이 먼저 받는 경우, 포인트가 전액인 경우(카드 몫이 모두 0), 전액 할인된 품목(모든 몫이 0), 금액이 `long` 상한에 가까워도 넘치지 않는 경우, 한도를 넘는 쿠폰과 포인트의 거부. 그리고 C-2: 고정 seed `20270101`로 주문 1,000건(품목 1~20개, 쿠폰과 포인트는 0부터 상한까지)을 만들어 몫이 모두 0 이상, 품목마다 합이 맞고, 쿠폰·포인트·카드의 합이 입력과 같은지 본다.

- [ ] **Step 2: `QuoteAllocator`를 구현한다.** 비례 배분은 한 메서드로 두고 쿠폰과 포인트에 두 번 쓴다. 곱셈은 `BigInteger`다.

Run: `./gradlew --offline :test --tests '*QuoteAllocatorTest'` → 통과

- [ ] **Step 3: 저장의 실패하는 테스트를 쓴다(`QuotePaymentTest`).**

| 테스트 | 기대 |
|---|---|
| `cardAndPointPaymentStoresQuote` | 5.2의 표와 같은 행 2개. 카드 합 65,000과 포인트 합 20,000이 Leg 금액과 같다 |
| `pointOnlyPaymentStoresQuote` | 카드 몫이 모두 0 |
| `orderWithoutItemsStoresNoQuote` | 확정본 0건, 결제는 `PAID` |
| `itemsNotMatchingOrderAmountAreRejected` | `AMOUNT_MISMATCH`, 결제·멱등·확정본 행 0건 |
| `itemRefsDifferingOnlyInCaseAreDistinct` | `A`와 `a`가 각각 저장된다 |
| `repaymentAfterFailureUsesNewPrices` | 거절된 결제 뒤 품목 가격과 주문 금액을 바꿔 다시 결제하면 새 확정본이 새 가격이고 옛 확정본은 그대로 |

- [ ] **Step 4: 저장을 구현한다.** `PaymentPreparation`의 카드 경로와 포인트 단독 경로에서 Payment를 저장한 직후, 포인트 잠금을 잡기 전에 `QuoteRecorder.record`를 부른다.

Run: `./gradlew --offline :test --tests '*QuotePaymentTest' --tests '*QuoteAllocatorTest' --tests '*PaymentServiceIntegrationTest' --tests '*PointPaymentTest' --tests '*PaymentApiTest'` → 통과

- [ ] **Step 5: 커밋** `feat: 결제할 때 품목별 금액 확정본을 남긴다`

---

### Task 4: 취소 건과 부분 금액의 확정

설계 5.4, 5.5, 5.3의 "취소 건으로 응답하기". 이 Task에서는 API로 부분 취소를 시작할 수 없다. 전액 취소를 새 구조로 옮기고, 부분 금액은 도메인과 서비스 테스트로 확인한다.

**Files:**
- Create: 파일 표의 Task 4와 저장소 `PaymentCancelRepository`, `PaymentCancelItemRepository`, `point/infrastructure/PointRestoreLotRepository`
- Modify: `payment/domain/{Payment,PaymentLeg,PaymentEntry,CardLedgerEvidence}.java`, `payment/application/{CancelPreparation,CancelService,CancelCompletion,AttemptResultApplier,PointLegSettlement,PreparedCancel,PaymentQuery}.java`, `point/application/PointReservationService.java`, `point/domain/{PointReservation,PointReservationLot,PointLedgerEntry}.java`, `shared/idempotency/IdempotencyRequest.java`
- Test: `payment/domain/PaymentTest`·`PaymentLegTest`·`PaymentEntryTest`·`CardLedgerEvidenceTest`, `payment/domain/PaymentCancelTest`(새), `point/domain/RestoreAllocatorTest`(새), `PointLedgerEntryTest`, `PointSchemaTest`, `PointReservationServiceTest`, `PointCancelTest`, `CancelServiceIntegrationTest`, `SchemaConstraintTest`

**Interfaces:**
- Consumes: Task 2의 열과 제약
- Produces:
  - `PaymentCancel.start(long paymentId, Money card, Money point, Long attemptId, Instant now)`, `complete(Instant)`, `reject(Instant)`, `markNotProcessed(Instant)`, `status()`, `cardAmount()`, `pointAmount()`. `IN_PROGRESS`가 아니면 전이는 `IllegalStateException`. `PaymentCancelRepository.findByAttemptId(long)`.
  - `PaymentCancelItem.of(long cancelId, long quoteLineId)`, `complete()`. `PaymentCancelItemRepository.findByCancelId(long)`.
  - `PaymentEntry.canceled(PaymentAttempt attempt, Long cancelId, Instant now)`(보상 취소는 `null`), `PaymentEntry.pointRestored(long legId, long cancelId, Money amount, Instant now)`, `pointRestoreRef(long legId, long cancelId)` = `POINT:RESTORE:{legId}:{cancelId}`.
  - `PaymentLeg.completeCancel(Money share)`(CARD, `CANCELING`에서), `cancelPoint(Money share)`(POINT, `APPROVED`에서). 누적액이 Leg 금액과 같아지면 `CANCELED`, 작으면 `APPROVED`, 넘으면 예외이며 아무것도 바꾸지 않는다. 보상 취소의 `markCanceled()`는 그대로 쓴다.
  - `CardLedgerEvidence.requireCancel(PaymentLeg leg, PaymentAttempt attempt, PaymentEntry entry, long cancelId, Money share)`. `require`의 검사에서 금액을 "시도 = 원장 = 몫"으로 바꾸고, 원장의 `cancelId`가 같은지를 더한다.
  - `record CancelLedger(PaymentLeg leg, PaymentEntry authorization, Money share, PaymentEntry cancellation, LegStatus statusBefore, Money canceledBefore, Money canceledTotal)`. `cancellation`은 몫과 상관없이 **모든 Leg에서** (`legId`, `cancelId`)로 DB에서 찾은 이번 원장이고 없으면 null이다. `statusBefore`와 `canceledBefore`는 `CancelFinalizer`가 Leg를 바꾸기 직전의 상태와 누적액, `canceledTotal`은 그 Leg의 `CANCEL` 원장 합이다.
  - `PaymentEntryRepository.findCancellation(long legId, long cancelId): Optional<PaymentEntry>`와 `sumCanceled(long legId): long`.
  - `Payment.completeCancel(long cancelId, List<CancelLedger> ledgers, Instant now)`가 `markCanceled`를 대신한다. 설계 5.4의 I-03을 검사하고 `PAID` 또는 `CANCELED`로 간다. 이번 원장의 `cancelId`가 인자와 같아야 한다. 같은 Leg에서 금액이 같은 앞 취소의 원장이 섞여도 여기서 막힌다. Leg마다 `canceledAmount = canceledBefore + share = canceledTotal`이어야 하므로, 몫이 0인 Leg의 누적액이 바뀌어도 막힌다. 몫이 0인 Leg는 상태도 `statusBefore`와 같아야 한다.
  - `CancelFinalizer.complete(Payment payment, PaymentCancel cancel, PaymentLeg cardLeg, PaymentEntry cardEntry, Instant now)`. 카드 몫이 0이면 `cardEntry`가, 카드 Leg가 없는 결제면 `cardLeg`도 null이다. POINT Leg 잠금과 복원, 품목 완료, 취소 건 완료, `Payment.completeCancel`까지 한다. 카드 원장은 부르는 쪽이 먼저 저장하고, 두 Leg의 상태와 누적액을 읽어 둔 뒤 `completeCancel(share)`과 `cancelPoint(share)`를 부르는 것은 이 클래스다. 몫이 0인 Leg는 바꾸지 않되 근거에는 넣는다.
  - `PointReservationService.restore(long legId, long memberId, Money legAmount, long cancelId, Money amount): RestoreOutcome`.
  - `RestoreAllocator.allocate(List<PointReservationLot> allocations, Map<Long, PointLot> lots, Money amount): List<LotRestore>`, `record LotRestore(long reservationLotId, long lotId, Money amount)`.
  - `PaymentQuery.cancelOutcome(long paymentId, Long cancelId): CancelOutcome`. 취소 건과 결제를 한 읽기 트랜잭션의 같은 스냅샷에서 읽는다. `cancelId`가 NULL이면 지금의 `kindOf(PaymentStatus)` 규칙이다.

- [ ] **Step 1: 도메인의 실패하는 테스트를 쓴다.**

```java
/** C-12a의 도메인 부분. 포인트가 먼저 다 취소된 결제에서 카드의 마지막 몫을 취소한다. */
@Test
void completesWhenPointLegWasFullyCanceledEarlier() {
    Payment payment = cancelingPayment(2);
    PaymentLeg card = cardLeg(1, CANCELED, canceled(1));
    PaymentLeg point = pointLeg(1, CANCELED, canceled(1));

    payment.completeCancel(CANCEL_ID, List.of(
            new CancelLedger(card, authorized(card), won(1), canceledEntry(card, 1), CANCELING, won(0), won(1)),
            new CancelLedger(point, used(point), won(0), null, CANCELED, won(1), won(1))), NOW);

    assertThat(payment.status()).isEqualTo(PaymentStatus.CANCELED);
}
```

  나머지 `PaymentTest`: 한 Leg만 전액이면 `PAID`, 모두 일부면 `PAID`. 다음은 상태를 바꾸지 않고 예외다: 몫이 양수인데 원장이 없음, 몫이 0인데 이번 원장이 있음, 몫이 0인데 누적액이나 상태가 바뀜, 원장 금액 ≠ 몫, **금액은 같지만 다른 취소 건의 원장**, 원장 합 ≠ `canceledAmount`, 누적액이 전액인데 Leg가 `APPROVED`, 일부인데 `CANCELED`, Leg가 빠짐. `RestoreAllocatorTest`: 만료가 늦은 순, 같은 만료는 Lot ID 큰 순, 이미 일부 복원된 적립분의 남은 몫만 사용, 남은 합을 넘으면 예외.

- [ ] **Step 2: 도메인을 구현한다.** 새 메서드를 더하기만 한다. 호출부가 쓰는 옛 메서드(`Payment.markCanceled`, 인자 없는 `PaymentLeg.cancelPoint`, `PaymentEntry.canceled(attempt, now)`와 `pointRestored(legId, amount, now)`, 세 인자 `PointReservationService.restore`, `PointLedgerEntry`의 옛 복원 팩토리)는 Step 6까지 남겨 둔다. `--tests`로 걸러도 전체 소스와 테스트가 컴파일돼야 하기 때문이다.

Run: `./gradlew --offline :test --tests 'com.paymentlab.payment.domain.*' --tests 'com.paymentlab.point.domain.*'` → 통과

- [ ] **Step 3: 포인트 부분 복원의 실패하는 테스트를 쓴다(`PointReservationServiceTest`).** `point_restore_lot.cancel_id`는 FK이므로 실제 `payment_cancel` 행을 만드는 도우미(`newCancel(legId, pointAmount): long`)를 더한다. 예외를 기대하는 테스트는 메시지나 원인까지 확인해, FK 위반으로 통과하지 않게 한다. "행 변화 없음"을 보는 `support/PointInvariants.Snapshot`에 `point_restore_lot`과 `restored_amount`를 더한다.

| 테스트 | 기대 |
|---|---|
| `restoresInThreePartsLatestExpiryFirst` (C-10) | 적립분 3개(하나는 복원 시점에 만료)에서 쓴 포인트를 세 번에 나눠 복원. 늦게 만료되는 것부터 채우고 만료분은 복원 뒤 만료. `PointInvariants`가 통과하고 예약은 마지막에만 `RESTORED` |
| `sameCancelRestoresOnce` | 같은 `cancelId`로 두 번 부르면 두 번째는 `ALREADY_RESTORED`, 행 변화 없음. 금액을 다르게 부르거나 `point_restore_lot`의 금액을 훼손한 뒤 부르면 예외 |
| `restoreBeyondRemainingFails` | 남은 복원 가능액을 넘으면 예외, 행 변화 없음 |
| `restoreKeepsConcurrentUseAndEarn` | 두 번의 부분 복원 사이에 같은 회원이 새 예약과 적립을 해도 잔액, 적립분, 원장이 맞는다 |

- [ ] **Step 4: 포인트 복원을 구현한다.** 원장 참조는 (`PAYMENT_CANCEL`, `cancelId`)와 (`CANCEL_RESTORE`, `point_restore_lot` ID)다. 지금 `restore`가 하는 검사(회원, 예약 금액, `USE` 원장, 배분 합, Lot 소유)는 모두 남긴다. `PointLedgerEntryTest`의 복원 참조 기대값, `PointReservationServiceTest`의 `RESTORE` 참조(283~285행)와 즉시 만료 참조(322~330행)의 기대값과 조회 SQL, 대소문자 불일치 자료는 새 참조로 바꾼다. 이 클래스의 기존 복원 테스트는 모두 실제 취소 건을 만들고, 다시 부를 때는 같은 ID를 쓴다. `PointSchemaTest`의 "같은 참조에서 action만 다르면 허용"은 참조가 같은 두 행을 직접 만들어 뜻을 지킨다.

Run: `./gradlew --offline :test --tests '*PointReservationServiceTest' --tests '*PointSchemaTest'` → 통과

- [ ] **Step 5: 취소 흐름의 실패하는 테스트를 쓴다(`CancelServiceIntegrationTest`).**

| 테스트 | 기대 |
|---|---|
| `fullCancelCreatesOneCancelRecord` | 전액 취소에 취소 건 1건(`COMPLETED`), 카드·포인트 금액이 Leg와 같고 두 원장의 `cancel_id`가 그 건이다 |
| `closedKeyStaysRejected` (C-17) | 품목 없는 결제에서 키 A가 거절된 경우와 미처리(`DROP_BEFORE_SAVE`와 기한 경과)로 닫힌 경우 각각, 키 B가 진행 중일 때와 완료된 뒤 A를 재전송하면 `REJECTED`. A의 새 시도는 0건 |
| `firstRequestReportsOwnCancelWhenRecoveryWins` (C-9a의 앞부분) | 결제사 호출 뒤 TX2 전에 복구가 먼저 확정하면 최초 요청은 `CANCELED` |
| `legacyIdempotencyRowFollowsPaymentStatus` | `payment_cancel_id`가 NULL인 행은 지금 규칙으로 응답한다 |
| `brokenZeroShareLegRollsBackEverything` | 카드만 취소하는 취소 건에서 확정 직전에 POINT Leg의 `CANCEL` 원장을 그 취소 건으로 끼워 넣으면, 확정이 실패하고 시도·원장·누적액·취소 건이 모두 그대로다. 결제는 `CANCELING`에 남는다 |
| `compensationHasNoCancelRecord` | 보상 취소가 끝나도 취소 건 0건, CARD Leg의 누적액은 전액 |

- [ ] **Step 6: 취소 흐름을 옮긴다.** 끝나면 Step 2에 적은 옛 메서드를 지우고, 그것을 시험하던 테스트는 같은 상황을 새 메서드로 확인하게 옮긴다. `SchemaConstraintTest`의 `PaymentEntry.canceled` 호출도 함께 맞춘다.
  - `CancelPreparation.start`: 시도를 저장한 뒤 취소 건을 만들고 멱등 행에 연결한다. 확정본이 있는 결제면 모든 품목을 취소 품목으로 넣는다(`fullCancelCreatesOneCancelRecord`를 확정본이 있는 결제로도 돌려 모든 품목의 `completed_line_id`를 확인한다). `CANCELING`, `CANCELED`에서 관찰한 요청의 멱등 행은 진행 중이거나 마지막으로 완료된 취소 건에 연결한다. 없으면 NULL이다.
  - `AttemptResultApplier.cancel`, `cancelRejected`, `cancelNotProcessed`: 인자는 그대로 두고 시도 ID로 취소 건을 찾는다. 없으면 `IllegalStateException`이다.
  - 포인트 단독 취소도 `CancelFinalizer`를 쓴다.
  - `CancelService`의 응답은 세 갈래다.
    - 이 요청의 결과가 반영됐으면 그 종류
    - **새 키가 진행·완료된 취소를 관찰했으면 지금처럼 잠금 시점의 종류와 본문**(`lockTimeKind`, `lockTimeView`). 뒤에 그 취소가 끝나도 바뀌지 않는다
    - 같은 키의 재생이거나, 이 요청이 시작한 취소의 결과를 반영하지 못했으면 `PaymentQuery.cancelOutcome`

Run: `./gradlew --offline :test --tests 'com.paymentlab.payment.*' --tests 'com.paymentlab.point.*' --tests 'com.paymentlab.recovery.*' --tests '*CancelAcceptanceTest' --tests '*PointAcceptanceTest'` → 통과

- [ ] **Step 7: 전체 테스트를 돌리고 커밋한다.** 품목 없는 결제의 기존 테스트가 기대값 변경 없이 통과하는 것이 C-17이다. `feat: 모든 고객 취소를 취소 건으로 남기고 일부 금액을 확정할 수 있게 한다`

---

### Task 5: 품목 취소 API

설계 5.3, 5.8.

**Files:**
- Create: `payment/domain/CancelPlanner.java`, `payment/api/CancelRequest.java`, `payment/application/ItemView.java`
- Modify: `payment/api/{PaymentController,PaymentProblems}.java`, `payment/domain/PaymentErrorCode.java`, `payment/application/{CancelCommand,CancelPreparation,PaymentQuery,PaymentView,LegView}.java`, `payment/infrastructure/{PaymentRepository,PaymentLegRow}.java`, `shared/idempotency/PayloadHasher.java`
- Test: `payment/domain/CancelPlannerTest.java`, `payment/PartialCancelTest.java`, `payment/api/PartialCancelApiTest.java`, `acceptance/PartialCancelAcceptanceTest.java`(모두 새), `PayloadHasherTest`

**Interfaces:**
- Consumes: `PaymentQuoteLineRepository.findByPaymentId`, Task 4의 타입
- Produces:
  - `CancelCommand(Caller caller, String idempotencyKey, long paymentId, List<String> itemRefs)`. `itemRefs`가 null이면 남은 것 전부다. 세 인자 생성자는 null로 이어 준다.
  - `PayloadHasher.hashCancel(long paymentId, List<String> itemRefs)`. null이면 지금의 `hashCancel(paymentId)`와 같은 값이다. 아니면 `CANCEL|{id}|ITEMS`에 UTF-8 바이트 순으로 정렬한 품목마다 `|{바이트 길이}:{itemRef}`를 붙인다.
  - `CancelPlanner.plan(PaymentStatus status, List<LineState> lines, List<CancelState> cancels, List<String> itemRefs): CancelPlan`
    - `record LineState(long lineId, String itemRef, Money cardAmount, Money pointAmount)`, `record CancelState(long cancelId, CancelStatus status, Set<Long> lineIds)`(`IN_PROGRESS`와 `COMPLETED`만 넘긴다)
    - `sealed interface CancelPlan`과 그것을 구현하는 중첩 record `Start(Money cardAmount, Money pointAmount, List<Long> lineIds)`, `Observe(long cancelId)`, `AlreadyCanceled()`, `Refuse(PaymentErrorCode code)`
    - 확정본이 없는 결제(`lines`가 비었음)의 `Start`는 금액을 정하지 못하므로 `CancelPreparation`이 Leg 금액으로 채운다.
  - `PaymentView`에 `Money canceledAmount`, `List<ItemView> items`(없으면 JSON에서 뺀다). `LegView`에 `Money canceledAmount`. `record ItemView(String itemRef, Money cardAmount, Money pointAmount, boolean canceled)`.

- [ ] **Step 1: 판정의 실패하는 테스트를 쓴다.** 먼저 설계 5.8의 오류 코드를 `PaymentErrorCode`에 넣고 `PaymentProblems`의 두 switch에 상태와 설명을 함께 넣는다(`default`가 없어 하나라도 빠지면 컴파일되지 않는다). `CancelPlannerTest`는 설계 5.3 표의 1~9행을 한 줄씩 확인한다. 더해서 확인할 것:

```java
/** C-12b. 0원 품목을 남긴 채 결제가 전액 취소되면 그 품목은 영구히 취소할 수 없다. */
@Test
void lastPaidItemTakesFreeItemsWithIt() {
    CancelPlan plan = plan(PAID, lines(line(1, "A", 10_000, 0), line(2, "GIFT", 0, 0)), noCancels(), List.of("A"));

    assertThat(plan).isEqualTo(new Start(won(10_000), won(0), List.of(1L, 2L)));
}

@Test
void sameItemsAsCompletedCancelAreObservedEvenIfItTookFreeItems() {
    CancelPlan plan = plan(CANCELED, lines(line(1, "A", 10_000, 0), line(2, "GIFT", 0, 0)),
            List.of(new CancelState(7, COMPLETED, Set.of(1L, 2L))), List.of("A"));

    assertThat(plan).isEqualTo(new Observe(7));
}
```

  - 아직 낼 금액이 있는 품목이 남으면 0원 품목을 끌어오지 않는다.
  - 본문 없는 취소가, 일부만 대상으로 진행 중인 취소를 만나면 `CANCEL_IN_PROGRESS`, 남은 전부를 대상으로 진행 중이면 `Observe`.
  - `itemRefs`의 순서가 달라도 같은 집합이다.

- [ ] **Step 2: `CancelPlanner`와 `hashCancel`을 구현한다.** 해시 테스트: 순서가 달라도 같은 값, `["A|1:B"]`와 `["A", "B"]`가 다른 값, null은 지금의 값 그대로.

Run: `./gradlew --offline :test --tests '*CancelPlannerTest' --tests '*PayloadHasherTest'` → 통과

- [ ] **Step 3: 흐름과 API의 실패하는 테스트를 쓴다.** 설계의 번호와 테스트의 대응이다.

| 위치 | 테스트 |
|---|---|
| `PartialCancelTest` | C-1(B 취소 시 카드 26,000·8,000점·결제 `PAID`. 앱의 시도 금액과 **모의 결제사에 저장된 취소 금액**이 26,000이고, 나머지를 취소하면 39,000이다), C-3, C-6(`DELAY_AFTER_SAVE` 뒤 복구), C-7(`DROP_BEFORE_SAVE`와 기한 경과, 새 키로 재취소), C-8, C-9, C-9a, C-11, C-12(회로를 연 상태), C-12a(카드 먼저·포인트 먼저), C-12b |
| `PartialCancelAcceptanceTest` | C-4: 같은 품목, 서로 다른 키 20건 동시. 완료된 취소 건 1, 결제사 취소 1, `RESTORE` 1, 응답은 200 또는 202뿐. C-5: 품목 5개를 동시에 취소하고 409면 끝날 때까지 다시 시도. 결제 `CANCELED`, 누적액 = 승인 금액 |
| `PartialCancelApiTest` | C-14: 오류 코드와 HTTP 상태, 시작 전 거절은 멱등 행 0건, 시작 뒤 거절은 1건, 대소문자만 다른 품목. 잠금을 기다리는 사이 같은 키가 끝나면 재생(`CancelHooks.afterIdempotencyMiss`로 순서를 고정). 멱등 유일 제약이 실제로 충돌한 뒤 `findExisting`으로 가는 경우: 같은 품목이면 재생, 다른 품목이면 `IDEMPOTENCY_KEY_REUSED`(`sameKeyConcurrentCancelCollidesOnceAndReplays`의 방식) |
| `PartialCancelApiTest` | 본문 `null`, `{}`, `{"itemRefs":null}`, `{"itemRefs":[]}`, `{"items":["B"]}`, 중복, 101개, 65자, 공백은 400이고 결제가 그대로다. 0바이트는 전체 취소 |
| `PartialCancelApiTest` | 응답과 `GET`의 `canceledAmount`, `items`. 확정본이 없으면 `items` 필드가 없다. 부분 취소한 주문의 새 결제는 409 `ORDER_ALREADY_HAS_ACTIVE_PAYMENT` |

Run: `./gradlew --offline :test --tests '*PartialCancel*'`
Expected: 실패한다.

- [ ] **Step 4: 구현한다.**
  - **결제사에 보내는 금액은 이번 카드 몫이다.** `CancelPreparation`에서 Leg 전액(`leg.amount()`)을 쓰는 두 곳, `PaymentAttempt.cancelSending`과 `CancellationRequest`를 모두 바꾼다. 순서는 이번 카드 몫을 먼저 정하고(`Start.cardAmount()`, 확정본이 없으면 Leg 금액), 그 값 하나로 시도를 저장하고, 시도 ID와 같은 값으로 `PaymentCancel.start`를 만들고, 같은 값으로 `CancellationRequest`를 만드는 것이다. Leg 금액이 하나라도 남으면 일부만 취소하려다 결제사에서 전액이 취소된다.
  - `CancelPreparation.prepare`: Payment를 잠근 뒤 확정본, 진행·완료된 취소 건을 읽어 `CancelPlanner`로 정한다. `Refuse`와 회로 차단은 던지기 직전에 같은 키를 다시 조회한다. `Observe`는 잠금을 쥔 채 `canceledAmount`와 `items`까지 담은 본문을 만든다.
  - 멱등 해시는 `prepare`와 `findExisting` 두 곳 모두 `hashCancel(paymentId, itemRefs)`로 계산한다. 뒤의 것은 유일 제약 충돌로 TX1이 롤백된 뒤에 쓰인다.
  - 카드 몫이 0이면 Payment만 `CANCELING`으로 바꾸고 `CancelFinalizer`로 같은 트랜잭션에서 끝낸다. 회로를 보지 않는다.
  - 컨트롤러는 본문이 0바이트일 때만 전체 취소로 본다. 본문의 엄격한 JSON 규칙은 결제 요청과 같다.
  - `PaymentQuery`의 결제와 품목은 한 읽기 트랜잭션의 같은 스냅샷에서 읽는다.

Run: `./gradlew --offline :test --tests '*PartialCancel*' --tests 'com.paymentlab.payment.*' --tests '*CancelAcceptanceTest'` → 통과

- [ ] **Step 5: 전체 테스트를 돌리고 커밋한다.** `feat: 품목을 골라 취소하는 API를 더한다`

---

### Task 6: 부분 취소의 정산

설계 5.7.

**Files:**
- Modify: 파일 표의 Task 6
- Test: `acceptance/SettlementAcceptanceTest.java`, `AcquisitionRulesTest`, `AcquisitionRequestCreatorTest`, `AcquisitionSubmitterTest`, `AcquisitionReconcileTest`, `BatchPlanTest`, `DailyChainWorkerTest`, `settlement/infrastructure/FactsReaderBatchTest`(117, 179행의 호출을 새 메서드로 옮긴다)

**Interfaces:**
- Produces:
  - `CardLedgerReader.findFullCancels(Collection<Long> legIds): Map<Long, Long>`. 카드 `CANCEL` 원장의 합이 `AUTHORIZE` 금액과 같은 Leg만, 값은 마지막 취소 원장 ID다. `findCancelEntryIds`와 `findCancelEntryId`를 대신한다.
  - `CardLedgerReader.isFullyCanceled(long legId): boolean`. `cancelEntryExists`를 대신한다.
  - `AcquisitionFacts.fullCancelEntryId()`. `cancelEntryIdOnLeg`를 대신한다.

- [ ] **Step 1: C-15를 먼저 쓰고 실패를 기록한다.** `SettlementAcceptanceTest`에 더한다. 카드 65,000원·포인트 20,000점인 5.2의 주문을 쓰고, 그룹의 순매입이 양수가 되게 다른 매입을 섞는다.

| 테스트 | 기대 |
|---|---|
| `c15_partialCancelBeforeAcquisitionStillClaimsTheRest` | B를 취소하고 그날 정산. 매입 청구 65,000원 `ACCEPTED`, 환불 26,000원 `ACCEPTED`(청구 작업을 두 번 실행), 지급 순액 + 수수료 = 매입 − 환불, 열린 이슈 0건, 마감됨 |
| `c15_partialCancelAfterAcquisitionIsRefunded` | 매입한 다음 날 취소. 둘째 날 환불 26,000원 |
| `c15_stepwiseFullCancelBeforeAcquisitionIsNetted` | 매입 전에 두 번에 나눠 전액 취소. 매입과 환불 둘 다 `NETTED` |
| `c15_mixedCancelsReconcileThroughDepositAndClose` | 매입 전 부분 취소, 매입 후 부분 취소, 나눠서 전액 취소, 한 번에 전액 취소와 취소 없는 결제를 이틀에 섞는다. 두 날 모두 매입부터 입금 대사, 마감까지 실행한다. 그룹마다 지급 순액 + 수수료 = 매입 − 환불, 입금액 = 지급 순액, 열린 이슈 0건, 모든 그룹이 마감됨 |
| `c15a_lostPurchaseResponseIsNotNetted` | 매입 접수 뒤 응답 유실(`DELAY_RESPONSE`), 두 번에 나눠 전액 취소. 청구 작업을 다시 실행하면 같은 요청 ID의 매입이 `ACCEPTED`, 환불은 `deferred` 2. 한 번 더 실행하면 취소마다 환불 1건씩 `ACCEPTED` |
| `c15b_refundOnlyDayOpensNegativePayout` | 환불만 있는 날은 `NEGATIVE_PAYOUT`만 열리고 마감에서 빠진다 |

Run: `./gradlew --offline :test --tests '*SettlementAcceptanceTest'`
Expected: `c15_partialCancelBeforeAcquisitionStillClaimsTheRest`가 실패한다. 매입 청구가 `NETTED`라 남은 39,000원이 청구되지 않는다. **실패 메시지와, 그때의 `acquisition_request` 행(종류, 금액, 상태)을 보고서에 그대로 적는다.** Task 8이 이 기록을 쓴다. 이 테스트가 통과한다면 멈추고 보고한다.

- [ ] **Step 2: 단위 수준의 실패하는 테스트를 쓴다.** `AcquisitionRequestCreatorTest`: `cancel_id`가 NULL인 전액 취소 원장(보상 취소, V15 이전의 취소)도 지금처럼 매입을 `NETTED`로 만든다. `AcquisitionRulesTest`: `ALREADY_CANCELED`로 거절된 매입은 전액 취소면 정상, 부분 취소면 `ACQUISITION_REJECTED`가 열린다. `AcquisitionSubmitterTest`: 보내지 않은 청구는 전액 취소일 때만 상계하고, 보낸 적 있는 청구는 전액 취소여도 다시 보낸다. `DailyChainWorkerTest`에 C-15c: 청구 기한 안이면 청구 단계를 다시 실행해 환불까지 보낸 뒤 다음 단계로, 기한을 넘기면 이후 영업일에 환불이 청구된다. 두 경우 모두 승인, 매입, 지급, 입금 대사까지 돌려 금액 불일치 이슈(`AMOUNT_MISMATCH`, `ACQUISITION_AMOUNT_MISMATCH`, `PAYOUT_GROSS_MISMATCH`, `FEE_MISMATCH`, `DEPOSIT_SHORT`, `DEPOSIT_OVER`)가 0건인지 본다.

- [ ] **Step 3: 구현한다.** `findFullCancels`는 지금처럼 `SqlBatches`로 나누고 `uk_payment_entry_leg_action_cancel`을 `FORCE INDEX`로 쓴다. `BatchPlanTest`에 이 쿼리의 계획을 더한다(통계가 0행일 때도 `leg_id` 범위로 읽는다). `ReconcileStatementCountTest`의 문장 수가 늘지 않아야 한다.

Run: `./gradlew --offline :test --tests 'com.paymentlab.settlement.*' --tests '*SettlementAcceptanceTest' --tests '*SettlementScheduleAcceptanceTest'` → 통과

- [ ] **Step 4: 전체 테스트를 돌리고 커밋한다.** `fix: 부분 취소한 결제의 남은 금액을 매입 청구에서 빠뜨리지 않는다`

---

### Task 7: 강제 종료 실험 도구

설계 6.2, 6.3.

**Files:**
- Create: `bench/payment/cancel_kill.py`
- Modify: `bench/payment/bench.py`, `compose.yml`, `test_bench.py`, `README.md`, `bench/settlement/seed.py`, `bench/settlement/test_bench.py`

**Interfaces:**
- Produces: `python3 bench/payment/bench.py cancel-kill --jar J --label L`. 결과는 다른 명령처럼 `bench/payment/work/results/L.json`이고, 통과하지 못하면 1로 끝난다.

- [ ] **Step 1: 판정 함수의 실패하는 테스트를 쓴다.**

```python
def test_next_action(self):
    cases = {(200, None): 'done', (202, None): 'same-key', (409, 'CANCEL_IN_PROGRESS'): 'same-key',
             (503, 'PROVIDER_UNAVAILABLE'): 'same-key', (None, None): 'same-key',
             (422, 'CANCEL_REJECTED'): 'new-key', (409, 'ITEM_ALREADY_CANCELED'): 'fail', (500, None): 'fail'}
    for (status, code), expected in cases.items():
        self.assertEqual(expected, cancel_kill.next_action(status, code), (status, code))
```

  `(None, None)`은 연결이 끊기거나 시간이 넘어 답을 못 받은 것이다. `verdict(counts)`의 테스트: 설계 6.2 기준 표의 항목마다 하나씩 어긋나게 해 실패하는지, 죽인 순간 진행 중인 취소가 0이면 무효인지, `REJECTED`가 1건이라도 있으면 실패인지, 대조한 취소가 0건이면 실패인지 본다.

- [ ] **Step 2: 명령을 구현한다.**
  - compose의 두 모의 결제사에 `MOCKPG_ADMIN_FAULT_INJECTION_ENABLED: "${BENCH_MOCK_FAULTS:-false}"`를 더한다. 이 명령만 `BENCH_MOCK_FAULTS=true`로 두 컨테이너를 새로 만들고(남은 예약도 비워진다), 성공하든 실패하든 끝날 때 기본값으로 되돌린다. 다른 명령에서는 꺼져 있어야 한다.
  - 회원 30명에게 만료가 다른 적립분을 2개씩, 운영 API로 적립한다. 회원마다 주문 10건. 주문 n의 품목은 3개, 쿠폰과 포인트를 함께 쓰며, 금액은 n으로 정해 나누어떨어지지 않는 경우가 섞이게 한다.
  - 300건을 결제한 뒤, n이 3의 배수인 결제의 승인 거래마다 `DELAY_AFTER_SAVE` 3,000ms를 예약한다(앱의 응답 제한은 2초).
  - 스레드 10개가 품목 900개를 취소한다. 완료가 전체 품목의 3분의 1을 넘으면 앱을 `kill -9`하고, 그 직후 DB에서 진행 중인 취소 건수를 센 다음 5초 뒤 다시 띄운다.
  - `next_action`에 따라 0.5초 간격으로 다시 보낸다. 기한은 재시작 뒤 12분이다(결제사의 기한 5분에 조회 간격을 더한 값보다 넉넉하다). 넘으면 실패다.
  - 미확정 시도와 대기 중인 작업이 0이 된 뒤 SQL로 검산한다. 결과에 죽인 순간의 진행 중 건수, `NOT_PROCESSED` 건수, 새 키로 다시 보낸 건수, 마지막 확정까지의 시간을 남긴다.

- [ ] **Step 3: 정산 시드를 고친다.** `cancel()`이 Leg를 `CANCELED`로 바꿀 때 `payment_leg.canceled_amount` 열이 있으면 Leg 금액으로 채운다. 열이 있는지는 `information_schema`로 본다.

Run: `(cd bench/payment && python3 -m unittest -q) && (cd bench/settlement && python3 -m unittest -q)`
Expected: 모두 통과. 기존 테스트는 고치지 않는다.

- [ ] **Step 4: 짧게 한 번 돌려 도구를 확인한다.** 환경 변수나 숨은 인자를 두지 않고 모듈 상수(`ORDERS`, `MEMBERS`)를 줄여 부른다(주문 30건). 결과에서 강제 종료와 재시작이 실제로 일어났고 진행 중인 취소가 1건 이상이었는지 본다. 실제 측정은 Task 8이다.

- [ ] **Step 5: 커밋** `test: 부분 취소 도중 강제 종료를 재는 도구를 더한다`

---

### Task 8: 실험과 결과 기록

설계 6.2, 6.3, 7장. 메인 스레드가 직접 한다. 전원 연결, 저전력 모드 꺼짐, 다른 빌드 없음을 확인하고 시작한다.

**Files:** Create: `docs/performance/phase6b-partial-cancel.md`

- [ ] **Step 1: jar 두 개를 만든다.** 바꾸기 전은 `3e8e3f4`(main), 뒤는 Task 7까지의 커밋이다. 각각의 커밋과 SHA-256을 적는다.
- [ ] **Step 2: 강제 종료를 3회 돌린다.** 설계 6.2의 기준으로 판정한다. 무효 회차는 이유와 함께 적고 다시 한다.
- [ ] **Step 3: 정산 결과를 견준다.** 4,000건 `normal`과 `mismatch`를 같은 덤프로 두 jar에서 돌리고 `compare`가 차이 0인지 본다.
- [ ] **Step 4: 정산 시간을 잰다.** 10만 건 `normal`의 ②~⑥을 앞, 뒤, 뒤, 앞, 앞, 뒤 순서로 모두 6회 돌린다. 뒤의 중앙값이 앞의 1.2배 이하여야 한다. 넘으면 단계별 시간과 실행 계획으로 원인을 찾아 고치고 6회를 모두 다시 한다.
- [ ] **Step 5: 결과를 쓴다.** Task 6 Step 1의 실패 기록과 고친 뒤의 청구 행을 나란히 둔다. 측정 환경, 회차별 값, 무효 회차, 재지 않은 것을 적는다.
- [ ] **Step 6: 커밋** `docs: 부분 취소의 강제 종료와 정산 측정 결과를 기록한다`

---

### Task 9: 문서

설계 7장.

**Files:** 파일 표의 Task 9

- [ ] **Step 1: ADR 0012를 쓴다.** 맥락(취소가 여러 건이 되면 무엇이 겹치는가), 설계 4.1의 세 안, 결정, 치른 값(앞 취소가 확정될 때까지 다음 취소는 409), 다시 볼 조건.
- [ ] **Step 2: 기존 문서를 맞춘다.**
  - `decisions.md`: 이 Phase의 결정, 재생 규칙의 변화, 모의 결제사 계약의 변화, 이월 목록에서 "부분 취소" 정리.
  - `operations.md`: 취소 API의 본문과 오류 코드, V15 적용 절차(취소가 모두 확정된 뒤 옛 앱을 내리고 적용), 누적액·원장·포인트 대조 SQL, 매입 전 부분 취소는 청구를 두 번 실행해야 환불이 나간다는 것.
  - `README.md`: 전액 취소만 된다는 서술, 결과 표, 한계. `test-report.md`: 새 불변식과 테스트의 대응, 건수.
  - 대조 SQL은 문서에 적기 전에 실제 DB에서 한 번 돌려 본다.
- [ ] **Step 3: 확인한다.** 내부 링크가 깨지지 않았는지, 공개하면 안 되는 말이 없는지, 숫자가 측정 원본과 XML 합계와 같은지.
- [ ] **Step 4: 커밋** `docs: 부분 취소의 결정과 운영 방법을 적는다`

---

## 완료 뒤

브랜치 전체를 한 번 더 검토받는다. push, PR, merge는 사용자가 정한다.
