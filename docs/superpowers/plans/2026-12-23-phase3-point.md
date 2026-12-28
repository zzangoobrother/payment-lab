# Phase 3 포인트 원장과 복합결제 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 포인트 계정·Lot·원장·예약을 만들고, 카드+포인트 복합결제와 포인트 단독 결제, 전액 취소 복원, 카드 승인 후 포인트 확정 불가 시의 보상 취소를 구현해 T06·T07·T08b와 I-04를 검증한다.

**Architecture:** 포인트는 `com.paymentlab.point`가 소유하고 `payment`가 호출한다(`point`는 `payment`·`recovery`·`ops`를 import하지 않는다). 예약은 결제 TX1에서, 확정·해제·복원은 카드 결과를 반영하는 `AttemptResultApplier`(요청 경로 TX2와 복구 작업자 공용)에서 같은 로컬 트랜잭션으로 처리한다. 보상 취소는 `SEND_COMPENSATION_CANCEL` 복구 작업이 보내고, 미확정이면 기존 `INQUIRE_CANCELLATION` 조회 경로로 넘긴다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Spring Data JPA(Hibernate 7), Testcontainers, JUnit 5, AssertJ, MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-22-phase3-point-design.md` (설계 리뷰 반영본, 커밋 `1cd9f6d`). 각 Task는 표시한 절을 함께 읽는다. 리뷰 원문은 `docs/superpowers/reviews/2026-12-22-phase3-point-design-review.md`(설계 리뷰), `docs/superpowers/reviews/2026-12-23-phase3-point-plan-review.md`(계획 리뷰, 이 판에 반영).

## Global Constraints

- 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 커밋 메시지 끝에는 작성 세션이 지정한 `Co-Authored-By` 트레일러를 붙인다(모델명은 실제 작성 모델을 따른다).
- 패키지 의존: `payment` → `point` 허용. `point`는 `payment`·`recovery`·`ops`를 import하지 않는다. `payment`는 `recovery`·`ops`를 import하지 않는다. `ops` → `point`·`payment` 허용.
- 락 순서: 결제 쪽(`orders` 또는 `payment` → `payment_leg`(CARD) → `payment_attempt`, 복구 경로는 `recovery_task`까지) → POINT `payment_leg` → `point_reservation` → `point_account` → `point_lot`. 포인트 행을 먼저 잡고 결제 쪽 행을 잡는 경로 금지.
- 같은 회원의 Lot 변경(예약·확정·해제·복원·적립)은 모두 `point_account` 행 잠금을 먼저 쥔다. 이것이 Lot 잠금 교착이 없다는 근거다(계획 리뷰 P3-1). Lot은 그 아래에서 ID 오름차순으로 잠그되, 실제 잠금 순서는 인덱스 스캔 순서이므로 Task 2가 쿼리와 인덱스를 고정하고 EXPLAIN으로 확인한다.
- 외부 호출 전에 SENDING Attempt와 복구 작업이 커밋돼 있어야 한다. 결제사 호출 중 트랜잭션·락을 잡지 않는다.
- 금액은 `Money`(0 이상). 원장 `delta`의 부호는 엔티티가 DB 값을 만들 때만 붙인다(EARN·RESTORE +, USE·EXPIRE −).
- 만료 경계: `expires_at > now`면 유효, `expires_at <= now`면 만료. 예약·`spendable`·복원 모두 같은 경계.
- 예약 TTL(`point_reservation.expires_at`) = 예약 시각 + 30분. 이 값으로 해제하는 작업은 만들지 않는다.
- 원장 참조: EARN(`EARN`, earnRef), USE·RESTORE(`PAYMENT_LEG`, POINT Leg ID), EXPIRE(`RESTORE_LOT`, `point_reservation_lot.id`). `payment_entry.source_ref`는 `POINT:USE:<legId>`, `POINT:RESTORE:<legId>`, `attempt_id` NULL.
- 결제사 이름 예약어: `CANCEL`, `POINT`.
- 보상 시도 상한 3회(`payment.compensation.max-attempts`, 기본 3, 허용 범위 1~3. 범위 밖이면 기동 실패), 2번째 +5초, 3번째 +15초(직전 보상 Attempt를 닫은 시각 기준). 지연이 정의된 범위까지만 설정을 허용한다(계획 리뷰 P3-2).
- 보상 취소는 전송 직전 짧은 트랜잭션에서 결제·Leg·Attempt·작업을 검증한 값으로만 요청을 만든다. 검증 실패면 전송하지 않는다(계획 리뷰 P1-1).
- 보상 경로는 포인트 행(예약·계정·Lot·포인트 원장)을 하나도 바꾸지 않는다.
- 응답 코드: 포인트 부족 422 `INSUFFICIENT_POINTS`, RECOVERING 202, RECOVERING 취소 409 `PAYMENT_NOT_CANCELABLE`, 운영 재시도 거부 409 `OPS_RETRY_NOT_ALLOWED`.
- 로그에 금액·authToken·외부 거래 ID·운영 토큰을 남기지 않는다.
- 시각은 DATETIME(6)·UTC, 저장 전 `truncatedTo(MICROS)`. 테스트에서 `Timestamp.from` 금지, UTC `LocalDateTime` 사용.
- 테스트 대기는 조건 폴링(상한 5초). 빌드는 `./gradlew --offline`.
- 카드 단독 결제의 요청·응답·멱등 해시는 바뀌지 않는다(기존 테스트 전부 통과).

## Review Focus

1. 복합결제의 카드가 UNKNOWN인 동안 같은 키 재요청 → 새 예약·새 Attempt 없이 202, `point_reservation` 1행. → Task 6 `sameKeyReplayDuringUnknownDoesNotReserveAgain`.
2. 포인트 단독 결제를 서로 다른 키로 동시에 취소 2건 → 둘 다 200 CANCELED, RESTORE·`payment_entry` CANCEL 각 1건. → Task 8 `concurrentPointOnlyCancelsRestoreOnce`.
3. 계정이 없는 회원의 포인트 결제 → 422, `point_account`·`payment`·멱등 행 0개(계정을 만들지 않는다). → Task 6 `memberWithoutAccountIs422WithoutRows`.
4. 같은 회원에 대해 예약(새 복합결제 TX1)·확정(다른 결제 TX2)·복원(또 다른 결제 취소)·적립이 동시에 실행 → 교착 없이 모두 완료, I-04 성립. → Task 8 `pointMutationsOfSameMemberDoNotDeadlock`(복원까지 갖춘 Task에 둔다).
5. 카드 Leg가 있는데 `authToken` 누락 → 400 `INVALID_REQUEST`. 포인트 단독은 `authToken` 없이 201. Leg 순서 `[POINT, CARD]`도 허용. → Task 6 `authTokenRequiredOnlyWithCardLeg`, `legOrderDoesNotMatter`.

---

### Task 1: M-6 FK와 테스트 정리 순서 (설계 §5.10)

**Files:**
- Create: `src/main/resources/db/migration/V6__payment_fks.sql`
- Modify: `src/test/java/com/paymentlab/support/IntegrationTest.java` (`TABLES_IN_DELETE_ORDER`: `idempotency_request`와 `orders`를 `payment`보다 앞으로)
- Modify: `src/main/java/com/paymentlab/shared/logging/SqlFailureSummary.java`의 제약 허용 목록(새 FK 이름 2개)
- Test: `src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java`

**Interfaces:**
- Produces: FK `fk_idempotency_request_payment`(`idempotency_request.payment_id → payment.id`), `fk_orders_active_payment`(`orders.active_payment_id → payment.id`).

설계는 "V6 첫 부분"이라 했지만 FK만 롤백할 수 있도록 별도 마이그레이션으로 둔다. 포인트 스키마는 Task 2의 V7이다.

- [ ] **Step 1: 실패 테스트** — `SchemaConstraintTest`에 추가

```java
@Test void idempotencyRowWithUnknownPaymentIsRejected() { /* INSERT payment_id=999999 → DataIntegrityViolationException, 제약 이름 fk_idempotency_request_payment */ }
@Test void orderActivePaymentMustExist() { /* UPDATE orders SET active_payment_id=999999 → 위반 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*SchemaConstraintTest'` → 두 테스트 FAIL(위반 없음).
- [ ] **Step 3: 구현** — V6에 두 FK. 기존 행 중 고아가 있으면 마이그레이션이 실패해야 한다(정리 SQL을 넣지 않는다). `SqlFailureSummary` 허용 목록 대조 테스트가 요구하는 이름을 추가하고, `IntegrationTest` 삭제 순서를 고친다.
- [ ] **Step 4: 동시성 회귀 확인** — `./gradlew --offline :test --tests '*PaymentConcurrencyAcceptanceTest' --rerun-tasks`를 3회 반복해 모두 PASS(T01·T02, 교착 예외 없음). 이어서 전체 `./gradlew --offline :test --rerun-tasks` PASS.
- [ ] **Step 5: 판정 기록** — `docs/spec/decisions.md` "Phase 3 포인트 결정" 절을 만들고 M-6 결과(추가함, 근거: 부모 결제 행이 같은 TX1에서 생성되어 경합 없음, T01·T02 3회 통과)를 적고, 2b·2c 이월 목록의 M-6 줄을 "Phase 3 Task 1에서 해소"로 고친다. Step 4가 교착으로 실패하면 FK를 빼고 그 근거를 적은 뒤 이 Task를 문서만 커밋한다.
- [ ] **Step 6: 커밋** — "M-6: 멱등 행과 주문 활성 결제에 FK 추가".

---

### Task 2: 포인트 스키마(V7)와 도메인 (설계 §5.1, §5.2, §5.9 예약)

**Files:**
- Create: `src/main/resources/db/migration/V7__point.sql`
- Create (`com.paymentlab.point.domain`): `PointAccount`, `PointLot`, `PointLedgerEntry`, `PointLedgerAction`, `PointReservation`, `PointReservationStatus`, `PointReservationLot`, `LotAllocation`, `LotAllocator`
- Create (`com.paymentlab.point.infrastructure`): `PointAccountRepository`, `PointLotRepository`, `PointLedgerRepository`, `PointReservationRepository`, `PointReservationLotRepository`
- Modify: `IntegrationTest.TABLES_IN_DELETE_ORDER`(포인트 5개 테이블을 자식 먼저, `payment_leg`보다 앞), `SqlFailureSummary` 허용 목록
- Create (test support): `src/test/java/com/paymentlab/support/PointInvariants.java`
- Test: `src/test/java/com/paymentlab/point/domain/LotAllocatorTest.java`, `PointReservationTest.java`, `PointAccountTest.java`, `PointLedgerEntryTest.java`, `src/test/java/com/paymentlab/point/infrastructure/PointSchemaTest.java`

**Interfaces:**
- Produces:
  - `enum PointLedgerAction { EARN, USE, RESTORE, EXPIRE }`, `enum PointReservationStatus { HELD, CONFIRMED, RELEASED, RESTORED }`
  - `PointAccount.open(long memberId, Instant now)`; `reserve(Money, Instant now)`, `confirm(Money, Instant now)`(reserved·balance 감소), `release(Money, Instant now)`, `credit(Money, Instant now)`(balance 증가), `debit(Money, Instant now)`(balance 감소). 검사를 통과한 변경만 `updated_at`을 `now`(MICROS 절삭)로 갱신. 위반 시 `IllegalStateException`이며 아무것도 바꾸지 않는다. `balance()`, `reserved()`, `available()`
  - `PointLot.earn(long memberId, String earnRef, Money amount, Instant expiresAt, Instant now)`; `reserve(Money)`, `confirm(Money)`, `release(Money)`, `restore(Money)`, `expire(Money)`; `spendable()` = remaining − reserved; `isExpiredAt(Instant now)` = `!expiresAt.isAfter(now)`
  - `PointLedgerEntry.earn(long memberId, Money, String earnRef, Instant)`, `use(long memberId, Money, long legId, Instant)`, `restore(long memberId, Money, long legId, Instant)`, `expireRestored(long memberId, Money, long reservationLotId, Instant)`; `signedDelta()` (long)
  - `PointReservation.hold(long legId, long memberId, Money amount, Instant now)` (expiresAt = now + 30분), `confirm(Instant)`, `release(Instant)`, `restore(Instant)`. 같은 목표 상태 재요청은 무시하고 `false`, 전이하면 `true`, 허용 밖 전이는 `IllegalStateException`
  - `record LotAllocation(long lotId, Money amount)`; `LotAllocator.allocate(List<PointLot> lockedLots, Money amount, Instant now) -> List<LotAllocation>` — 만료 Lot 제외, `(expiresAt, id)` 오름차순 배분, 부족하면 빈 리스트가 아니라 `Optional.empty()`를 돌려준다: 시그니처는 `Optional<List<LotAllocation>>`
  - 리포지토리: `PointAccountRepository.findForUpdate(long memberId)`, `PointLotRepository.findAllOfMemberForUpdate(long memberId)` — 네이티브 `SELECT * FROM point_lot FORCE INDEX (idx_point_lot_member_id) WHERE member_id = ? ORDER BY id FOR UPDATE`(만료·가용 필터는 메모리에서. SQL에 `expires_at` 조건을 넣으면 `(member_id, expires_at, id)` 인덱스로 만료일 순서로 잠근다), `PointLotRepository.findAllByIdInForUpdate(Collection<Long>)`(PK 범위, ID 오름차순), `PointLotRepository.findByEarnRef(String)`, `PointReservationRepository.findByLegIdForUpdate(long legId)`, `PointReservationLotRepository.findByReservationIdOrderByLotIdAsc(long)`
  - 테스트 지원 `PointInvariants.check(JdbcTemplate, long memberId)` → 5.1의 네 등식(`balance = Σ ledger.delta`, `reserved = Σ HELD 예약 amount`, `Σ lot.remaining = balance`, `Σ lot.reserved = reserved`)과 `available ≥ 0`을 AssertJ로 단언. `PointInvariants.snapshot(JdbcTemplate, long memberId)` → 회원의 포인트 행 전체와 등식 결과를 값 객체로(P-6a·P-6b용)

**V7 내용**: 설계 §5.1 표 그대로 + 인덱스 `idx_point_lot_member_id (member_id, id)`(잠금 순서용, 설계 §5.1 표에 없는 추가 인덱스). `point_lot.earn_ref VARCHAR(64) utf8mb4_0900_bin UNIQUE NOT NULL`, `point_ledger.ref_id VARCHAR(64) utf8mb4_0900_bin`, `CHECK (delta <> 0)`, `point_reservation.status`에 4값 CHECK, `point_reservation.leg_id` UNIQUE + FK, `point_reservation_lot` FK 2개 + `U(reservation_id, lot_id)`, `CHECK (amount > 0)`.

- [ ] **Step 1: 실패 테스트**

```java
// LotAllocatorTest
@Test void allocatesNearestExpiryFirstAndSkipsExpired() {
    // lot1 expires +3d remaining 5,000; lot2 expires +1d remaining 3,000; lot3 expired(-1s) remaining 9,000
    assertThat(LotAllocator.allocate(List.of(lot1, lot2, lot3), Money.won(6_000), NOW).orElseThrow())
        .containsExactly(new LotAllocation(lot2.id(), Money.won(3_000)), new LotAllocation(lot1.id(), Money.won(3_000)));
}
@Test void lotExpiringExactlyNowIsExpired() {}
@Test void insufficientSpendableReturnsEmpty() {}
@Test void tieOnExpiryUsesLowerIdFirst() {}
// PointReservationTest
@Test void heldToConfirmedThenRestored() {}
@Test void confirmTwiceIsNoOp() { /* 두 번째 confirm → false, 상태 CONFIRMED */ }
@Test void releasedCannotBeConfirmed() { /* IllegalStateException */ }
@Test void heldCannotBeRestored() {}
// PointAccountTest
@Test void reserveBeyondAvailableThrowsAndKeepsState() {}
@Test void confirmMovesReservedAndBalanceTogether() { /* 30,000/20,000 → confirm 20,000 → 10,000/0 */ }
// PointLedgerEntryTest
@Test void signedDeltaFollowsAction() { /* EARN +, USE −, RESTORE +, EXPIRE − */ }
// PointSchemaTest extends IntegrationTest
@Test void accountReservedAboveBalanceIsRejected() {}
@Test void duplicateUseLedgerForSameLegIsRejected() { /* U(ref_type, ref_id, action) */ }
@Test void duplicateEarnRefIsRejected() {}
@Test void secondReservationForSameLegIsRejected() {}
@Test void lotLockQueryScansMemberIndexInIdOrder() { /* EXPLAIN: key = idx_point_lot_member_id, Extra에 filesort 없음 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests 'com.paymentlab.point.*'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces와 V7. 엔티티는 기존 결제 엔티티처럼 정적 팩토리 + `@Version`(`point_account`, `point_reservation`), 금액은 `MoneyConverter`.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 전체 `:test --rerun-tasks` PASS.
- [ ] **Step 5: 커밋** — "V7 포인트 스키마와 도메인".

---

### Task 3: 예약·확정·해제·복원 서비스 (설계 §5.2, §5.4, §5.6, §5.7 영구 실패 정의)

**Files:**
- Create (`com.paymentlab.point.application`): `PointReservationService`, `InsufficientPointsException`, `ConfirmResult`, `ConfirmBlock`
- Test: `src/test/java/com/paymentlab/point/application/PointReservationServiceTest.java` (IntegrationTest, `TransactionTemplate`으로 감싸 호출)

**Interfaces:**
- Consumes: Task 2 엔티티·리포지토리.
- Produces (`@Transactional(propagation = MANDATORY)`):
  - `PointReservation reserve(long legId, long memberId, Money amount)` — §5.2 1\~5단계. 만료 판정 시각은 계정·Lot 잠금 뒤에 `Clock`에서 읽는다(최종 리뷰 M-1). 계정 없음·`available` 부족·유효 Lot 가용 부족이면 `InsufficientPointsException`(아무 행도 만들지 않음. 계정이 없으면 계정도 만들지 않음)
  - `ConfirmResult confirm(long legId, long memberId, Money amount, Instant now)` — 예약(`findByLegIdForUpdate`) → 계정 → 배분 Lot(ID 오름차순) 잠금 후 §5.7의 네 조건을 읽기만 해서 검사. 모두 맞으면 예약 CONFIRMED, Lot·계정 차감, `point_ledger` USE를 쓰고 `ConfirmResult.Confirmed(PointReservation)`; 하나라도 어긋나면 아무것도 바꾸지 않고 `ConfirmResult.Blocked(ConfirmBlock)`. **CONFIRMED 재생은 없다**(계획 리뷰 P1-2): 이미 CONFIRMED·RELEASED·RESTORED면 `Blocked(NOT_HELD)`이고 아무 행도 바꾸지 않는다. 이 메서드를 같은 예약에 두 번 부르는 정상 경로가 없기 때문이다(포인트 단독 TX1은 한 번, 카드 반영은 Attempt 상태 가드로 한 번). 카드 반영 중 CONFIRMED 예약을 만나면 설계 §5.7의 "HELD가 아님" 영구 실패로 보상 경로에 간다. `payment_entry` 중복은 `Confirmed`일 때만 호출자가 AUTHORIZE를 쓰는 것으로 막고, `U(leg_id, action)`이 2차 방어다. Lot 만료는 다시 검사하지 않는다(설계 리뷰 P3-1)
  - `sealed interface ConfirmResult { record Confirmed(PointReservation reservation); record Blocked(ConfirmBlock reason); }`
  - `enum ConfirmBlock { NO_RESERVATION, NOT_HELD, MEMBER_MISMATCH, AMOUNT_MISMATCH, ALLOCATION_MISMATCH, LOT_MISMATCH, RESERVED_UNDERFLOW }`
  - **배분 Lot 검사(Task 3 외부 리뷰 P1-1·P2-2 반영)**: 확정·해제·복원 공통으로, 배분 합계는 예약 금액에서 배분액을 하나씩 빼는 방식으로 비교한다(남은 금액보다 큰 배분을 만나면 즉시 불일치, 마지막 잔액이 0일 때만 일치 — long 오버플로 없음, 빈 배분은 불일치). Lot은 `PointLotRepository.findAllOfMemberByIdInForUpdate(long memberId, Collection<Long> ids)`(`FORCE INDEX (PRIMARY) WHERE id IN (:ids) AND member_id = :memberId ORDER BY id FOR UPDATE`, 빈 목록이면 호출하지 않음)로 예약 회원 소유만 잠그고, 배분 Lot ID가 하나라도 결과에 없으면(없거나 다른 회원 소유) `LOT_MISMATCH`다. 계정 선잠금과 ID 오름차순은 그대로다
  - `ReleaseResult release(long legId, long memberId, Money amount, Instant now)` — `memberId`·`amount`는 호출자가 결제 원본(Payment 회원, POINT Leg 금액)에서 넘긴다(Task 3 외부 리뷰 P2-1). 예약 → 계정 → 배분 Lot을 잠근 뒤 **읽기만으로** 해제 안전 조건(예약 HELD, 예약 회원 = `memberId`, 예약 금액 = `amount`, 배분 합계 = 예약 금액, 각 Lot `reserved` ≥ 배분액, 계정 `reserved` ≥ 예약 금액)을 검사한다. 맞으면 RELEASED + Lot·계정 `reserved` 감소(원장 없음) → `ReleaseResult.Released`. 이미 RELEASED면 아무것도 바꾸지 않고 `Released`. 그 밖(예약 없음, CONFIRMED 등, 합계·`reserved` 불일치)은 아무것도 바꾸지 않고 `ReleaseResult.Skipped(ReleaseBlock)` — 예외를 던지지 않는다(Task 3 리뷰 판정: §5.7 원칙을 거절 경로에도 적용, 카드 실패 사실이 포인트 손상 때문에 롤백되지 않게 한다). 남은 HELD 예약은 §5.4 이상 예약("POINT Leg FAILED + 예약 HELD")이 된다
  - `sealed interface ReleaseResult { record Released(); record Skipped(ReleaseBlock reason); }`, `enum ReleaseBlock { NO_RESERVATION, NOT_HELD, MEMBER_MISMATCH, AMOUNT_MISMATCH, ALLOCATION_MISMATCH, LOT_MISMATCH, RESERVED_UNDERFLOW }`
  - `RestoreOutcome restore(long legId, long memberId, Money amount)` (`RESTORED`·`ALREADY_RESTORED`) — §5.6 1\~5단계 중 포인트 쪽(1\~4와 예약 RESTORED). 만료 판정 시각은 잠금 뒤에 읽는다. 이미 RESTORED면 회원·금액과 RESTORE 원장(`PAYMENT_LEG`, legId, +`amount`)을 확인한 뒤 `ALREADY_RESTORED`, 근거가 없으면 `IllegalStateException`(최종 리뷰 M-2). 복원 전에 예약 회원·금액이 `memberId`·`amount`와 같고, 그 POINT Leg의 USE 원장(`PAYMENT_LEG`, legId, USE)이 있으며 회원·차감액(−`amount`)이 일치하는지 확인한다. 어긋나면(배분 Lot 불일치 포함) 아무것도 바꾸지 않고 `IllegalStateException`(Task 3 외부 리뷰 P2-1). 만료 Lot 배분액은 같은 트랜잭션에서 EXPIRE(`RESTORE_LOT`)
- 호출자가 `payment_entry`에 쓰는 금액은 POINT Leg 금액(`pointLeg.amount()`)이다. 확정은 `amount` 인자로, 복원은 `memberId`·`amount` 대조로 예약 금액이 그 값과 같음을 이미 검증했으므로 따로 예약을 조회하지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void reserveLocksAccountAndAllocatesByExpiry() { /* 30,000 적립 후 20,000 예약: account (30,000, 20,000), 배분 행 합계 20,000 */ }
@Test void reserveFailsWhenOnlyExpiredLotsRemain() { /* balance 10,000 중 8,000 만료 → 2,001 실패, 2,000 성공 (P-8c 서비스 수준) */ }
@Test void memberWithoutAccountThrowsAndCreatesNothing() {}
@Test void confirmWritesUseOnce() { /* 첫 호출 Confirmed, USE 1건, PointInvariants.check 통과 */ }
@Test void secondConfirmIsBlockedWithoutChanges() { /* 정상 확정 뒤 다시 호출 → Blocked(NOT_HELD), USE 1건 그대로, snapshot 동일 */ }
@Test void confirmedWithoutUseIsBlocked() { /* SQL로 예약만 CONFIRMED(USE 없음) → Blocked(NOT_HELD), 포인트 행 불변 */ }
@Test void confirmBlockedLeavesAllPointRowsUntouched() { /* 예약 amount만 SQL로 변경 → Blocked(AMOUNT_MISMATCH), snapshot 전후 동일 */ }
@Test void confirmBlockedWhenAllocationSumDiffers() { /* ALLOCATION_MISMATCH */ }
@Test void confirmBlockedWhenNotHeld() { /* 정합 해제 후 → NOT_HELD */ }
@Test void confirmUsesReservedLotEvenIfExpiredSinceReservation() { /* P-11 서비스 수준 */ }
@Test void releaseRestoresAvailableWithoutLedger() { /* T07 서비스 수준: USE 0건 */ }
@Test void releaseSkipsCorruptedReservationWithoutChanges() { /* 배분 합계 불일치·예약 amount 변경·CONFIRMED 각각 → Skipped(사유), snapshot 동일, 예외 없음 */ }
@Test void restoreWithAllocationMismatchThrowsWithoutChanges() { /* 복원은 §5.6대로 불변식 위반 예외. 검사 후 전이라 snapshot 동일 */ }
@Test void restoreReturnsToOriginalLotsOnce() { /* RESTORE 1건, 두 번째 호출 무시 */ }
@Test void restoreToExpiredLotExpiresImmediately() { /* P-4: RESTORE +20,000, EXPIRE −(그 Lot 배분액), balance에 만료분 없음 */ }
```

각 테스트 끝에서 `PointInvariants.check` 호출(Blocked 테스트는 snapshot 비교).

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PointReservationServiceTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 잠금은 리포지토리의 `FOR UPDATE` 쿼리만 쓴다(엔티티를 먼저 읽지 않는다).
- [ ] **Step 4: 통과 확인** — PASS.
- [ ] **Step 5: 커밋** — "포인트 예약·확정·해제·복원 서비스".

---

### Task 4: 적립과 잔액 조회 운영 API (설계 §5.8 운영 API)

**Files:**
- Create (`com.paymentlab.point.application`): `PointEarnService`, `EarnCommand`, `EarnResult`, `EarnConflictException`, `PointBalanceQuery`, `PointBalanceView`
- Create: `src/main/java/com/paymentlab/ops/api/OpsPointController.java`, `src/main/java/com/paymentlab/ops/application/OpsPointService.java`, `src/main/java/com/paymentlab/ops/application/OpsPointEarnTransaction.java`
- Create (test support): `src/test/java/com/paymentlab/support/TestPoints.java`
- Modify: `ops/api/OpsErrorHandler.java`(`assignableTypes`에 `OpsPointController`), `ops/application/OpsErrorCode.java`(`EARN_REF_CONFLICT`), `ops/domain/OpsAuditLog.java`(동작 `EARN_POINTS`, 대상 `POINT_LOT`)
- Test: `src/test/java/com/paymentlab/ops/api/OpsPointApiTest.java`, `src/test/java/com/paymentlab/point/application/PointEarnServiceTest.java`

**Interfaces:**
- Produces:
  - `record EarnCommand(long memberId, Money amount, Instant expiresAt, String earnRef)`
  - `record EarnResult(long lotId, long memberId, Money amount, Instant expiresAt, boolean replayed)`
  - `PointEarnService.earn(EarnCommand, Instant now) -> EarnResult` — `Propagation.MANDATORY`(호출자 트랜잭션에 참여). §5.8 판정 순서 2\~4: `expiresAt` 마이크로초 절삭 → `earn_ref` 재생 판정(같으면 `replayed=true`, 다르면 `EarnConflictException`) → 신규만 `expiresAt > now`(어기면 `IllegalArgumentException`) → 계정 `INSERT ... ON DUPLICATE KEY UPDATE member_id = member_id` 후 `findForUpdate` → Lot·EARN·`credit`. `earn_ref` 유일 위반은 그대로 전파한다
  - 적립과 감사 로그는 같은 트랜잭션이다(계획 리뷰 P2-3). `OpsPointEarnTransaction.earn(EarnCommand, String operatorId, Instant now) -> EarnResult`(`@Transactional(READ_COMMITTED)`)이 `PointEarnService.earn`을 부르고, 신규(`replayed=false`)일 때만 같은 트랜잭션에서 감사 로그 1행을 저장한다. `OpsPointService.earn(EarnCommand, String operatorId) -> EarnResult`(`Propagation.NEVER`)이 시각을 읽어 이를 호출하고, `earn_ref` 유일 위반(`point_lot` 제약 이름으로만 판별)이면 롤백된 뒤 새 트랜잭션으로 한 번 더 호출한다(재생 판정으로 끝난다). `point`는 `ops`를 모르고, 트랜잭션 경계는 `ops`가 쥔다
  - 테스트 지원 `TestPoints.earn(long memberId, long amount, Instant expiresAt)`은 `TransactionTemplate`으로 `PointEarnService.earn`을 감싸 부른다(감사 로그 없음). Task 3·6\~10 테스트의 적립은 이것을 쓴다
  - `record PointBalanceView(long memberId, Money balance, Money reserved, Money available, Money spendable, List<LotView> lots)`; `PointBalanceQuery.view(long memberId, Instant now)` — 계정 없으면 모두 0, 빈 목록
  - `POST /v1/ops/points/earn` → 신규 201, 재생 200, 내용 상이 409 `EARN_REF_CONFLICT`, 형식·과거 만료 400 `INVALID_REQUEST`. 신규일 때만 감사 로그 1행
  - `GET /v1/ops/points/{memberId}` → 200 `PointBalanceView` JSON(`lots`는 `expiresAt`, `id` 오름차순)
  - (Task 4 외부 리뷰 반영) 적립 뒤 잔액이 `long` 범위를 넘으면 422 `POINT_BALANCE_LIMIT_EXCEEDED`(`PointEarnService.BalanceLimitExceededException` → `OpsErrorCode.POINT_BALANCE_LIMIT_EXCEEDED`). 계정 잠금 뒤 `amount > Long.MAX_VALUE − balance`면 `earnRef`를 다시 조회해 재생·충돌 판정을 먼저 하고, 없을 때만 거부한다. `memberId`는 POST·GET 모두 양수만 받고 0 이하는 400 `INVALID_REQUEST`. 근거는 `docs/spec/decisions.md` "Task 4 외부 리뷰 반영"

- [ ] **Step 1: 실패 테스트**

```java
@Test void earnCreatesAccountLotAndLedger() { /* 201, balance 30,000, EARN 1건, 감사 로그 1행 */ }
@Test void sameEarnRefReplaysAndDifferentContentIs409() { /* P-8 */ }
@Test void replayAfterExpiryIs200NotValidation400() { /* P-8a: 적립 → 시계를 만료 뒤로 → 같은 요청 200, 내용 변경 409 */ }
@Test void newEarnWithPastExpiryIs400() {}
@Test void concurrentSameEarnRefCreatesOneLot() { /* P-8b: 2건 동시, Lot 1, EARN 1, 응답 201+200 */ }
@Test void concurrentFirstEarnsOfSameMemberShareOneAccount() { /* P-8b: 서로 다른 earnRef 2건 동시 → 계정 1, Lot 2, balance = 합계 */ }
@Test void balanceSeparatesAvailableAndSpendable() { /* P-8c: available 10,000, spendable 2,000 */ }
@Test void pointsApiRequiresOpsToken() { /* 토큰 없음 401 */ }
@Test void auditFailureRollsBackEarn() { /* 감사 로그 저장소를 @MockitoSpyBean으로 예외 → 500, 계정·Lot·EARN 0건. 이후 같은 요청 201, 감사 로그 1·EARN 1 */ }
@Test void concurrentSameEarnRefWritesOneAuditLog() { /* 2건 동시 → 감사 로그 1, EARN 1 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*OpsPointApiTest' --tests '*PointEarnServiceTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces. 운영 헤더·인증은 기존 인터셉터가 `/v1/ops/**`로 처리한다.
- [ ] **Step 4: 통과 확인** — PASS, 끝에서 `PointInvariants.check`.
- [ ] **Step 5: 커밋** — "포인트 적립·잔액 조회 운영 API".

---

### Task 5: 결제 도메인의 다중 Leg·RECOVERING (설계 §5.1 `payment_entry`, §5.9)

**Files:**
- Modify: `payment/domain/Payment.java`, `PaymentLeg.java`, `PaymentEntry.java`, `PaymentStatus.java`, `FailureEvidence.java`, `gateway/adapter/GatewayProperties.java`, `gateway/routing/RoutePolicyLoader.java`, `payment/application/AttemptResultApplier.java`(새 시그니처 호출만)
- Test: `payment/domain/PaymentTest.java`, `PaymentLegTest.java`, `PaymentEntryTest.java`, `gateway/adapter/GatewayConfigTest.java`, `gateway/routing/RoutePolicyCacheTest.java`

**Interfaces:**
- Produces:
  - `PaymentStatus.RECOVERING` (`isFinal()` false)
  - `FailureEvidence.POINT_CONFIRMATION_FAILED`, `FailureEvidence.COMPENSATED`
  - `record LegLedger(PaymentLeg leg, PaymentEntry authorization, PaymentEntry cancellation)` (payment.domain, `cancellation`은 null 허용) — Leg 하나와 그 원장 근거를 묶는다(계획 리뷰 P1-3)
  - `Payment.markPaid(List<LegLedger> ledgers, Instant now)` — PROCESSING|UNKNOWN → PAID. 검사(하나라도 어긋나면 상태 불변, `IllegalStateException`, 메시지 접두 `승인 근거 불일치(I-02): `): Leg ID 중복 없음, 모든 Leg가 이 결제 소속·APPROVED, `authorization`이 있고 action AUTHORIZE·`legId` = 그 Leg·금액 = Leg 금액, `cancellation`은 null, Σ Leg 금액 = 결제 금액(모든 Leg 금액이 양수라 Leg 누락도 여기서 드러난다)
  - `Payment.markCanceled(List<LegLedger> ledgers, Instant now)` — CANCELING → CANCELED. 위 승인 검사에 더해 모든 Leg CANCELED, `cancellation`이 있고 action CANCEL·`legId` = 그 Leg·금액 = 그 Leg의 `authorization` 금액(I-03). 접두 `취소 근거 불일치(I-03): `
  - 검사 계층: 결제 소속·Leg 집합·Leg별 원장·금액·총액은 `Payment`가, 카드 Attempt ↔ 원장(Attempt SUCCEEDED, 활성 Attempt, `entry.attemptId`, `sourceRef`, Attempt 금액)은 `AttemptResultApplier`가 `PaymentAttempt`와 원장을 받는 정적 검사 `CardLedgerEvidence.require(PaymentLeg, PaymentAttempt, PaymentEntry, String operation)`(payment.domain, 기존 `requireLedgerEvidence`의 Attempt 부분을 옮김)로 한다. 포인트 Leg는 Attempt가 없어 `Payment` 검사만 받는다
  - `Payment.startRecovering(Instant now)` — PROCESSING|UNKNOWN → RECOVERING
  - `Payment.markFailed(FailureEvidence, Instant)` — 근거별 허용 상태를 default 없는 switch로 고정한다(Task 5 외부 리뷰 P1-1): `GATEWAY_DECLINED`·`CONFIRMED_NOT_PROCESSED`·`ALL_ROUTES_NOT_SENT`는 PROCESSING|UNKNOWN, `COMPENSATED`는 RECOVERING, `POINT_CONFIRMATION_FAILED`는 모든 상태에서 거부(POINT Leg의 `fail`에서만 쓰는 근거). 카드 승인이 남은 결제가 FAILED가 되어 같은 주문의 새 결제가 열리는 것을 막는다
  - `PaymentLeg.approvePoint()` (POINT, PROCESSING → APPROVED), `PaymentLeg.cancelPoint()` (POINT, APPROVED → CANCELED), `PaymentLeg.fail(FailureEvidence)`는 POINT에 `POINT_CONFIRMATION_FAILED`·기존 근거 허용, `PaymentLeg.switchActiveAttemptForCompensation(PaymentAttempt previous, PaymentAttempt next)` — CARD Leg CANCELING, 활성 = previous, previous NOT_SENT(`CONFIRMED_NOT_PROCESSED`)·CANCEL, next SENDING·CANCEL·같은 Leg일 때만
  - `PaymentEntry.pointUsed(long legId, Money amount, Instant now)`, `PaymentEntry.pointRestored(long legId, Money amount, Instant now)` (`attemptId` null). 참조 문자열은 `PaymentEntry.pointUseRef(long legId)`·`PaymentEntry.pointRestoreRef(long legId)`가 만들고 팩토리와 검증이 함께 쓴다
  - (Task 5 외부 리뷰 P2-1) `PaymentLeg.assignActiveAttempt`·`switchActiveAttemptForFailover`·`approve`는 CARD Leg 전용이다. 수단 검사는 Leg 상태·활성 Attempt 같은 조건 검사보다 먼저 한다. 단 `switchActiveAttemptForFailover`의 null 인자 검사(`IllegalArgumentException`)는 수단과 무관한 호출 오류라 그보다 앞에 둔다. POINT 승인은 `approvePoint`만 쓴다
  - (Task 5 외부 리뷰 P2-2) `Payment.markPaid`·`markCanceled`는 POINT Leg의 원장에 대해 `attemptId == null`과 `sourceRef`(승인 `POINT:USE:<legId>`, 취소 `POINT:RESTORE:<legId>`)를 검사한다. `markCanceled`는 승인·취소 원장을 모두 본다. 어긋나면 I-02·I-03 접두 예외, 상태 불변
  - 결제사 이름 `POINT` 예약어(설정·정책 적재 모두 거부, 기존 `CANCEL`과 같은 메시지 형식)

- [ ] **Step 1: 실패 테스트**

```java
@Test void markPaidRequiresAllLegsApprovedAndSumEqualsAmount() { /* 카드 80,000 + 포인트 20,000 = 100,000 → PAID; 포인트 Leg PROCESSING이면 예외, 상태 불변 */ }
@Test void markPaidRejectsCrossedAmountsWithMatchingTotal() { /* Leg 80,000·20,000인데 원장 70,000·30,000 → 예외, 상태 불변 */ }
@Test void markPaidRejectsEntryOfAnotherLeg() {}
@Test void markPaidRejectsDuplicateOrMissingLeg() { /* 같은 Leg 두 번 / 포인트 Leg 누락 → 예외 */ }
@Test void markCanceledRequiresCancelEqualToAuthorizationPerLeg() { /* 카드 CANCEL 금액 ≠ 카드 AUTHORIZE → 예외 */ }
@Test void markCanceledRejectsMissingCancellation() {}
@Test void cardLedgerEvidenceKeepsAttemptChecks() { /* 기존 PaymentTest의 Attempt 불일치 케이스를 CardLedgerEvidence로 옮겨 그대로 통과 */ }
@Test void recoveringFailsOnlyWithCompensated() {}
@Test void compensatedIsRejectedOutsideRecovering() {}
@Test void pointLegSkipsCancelingAndUnknown() { /* approvePoint → cancelPoint; markUnknown·startCancel은 POINT에서 예외 */ }
@Test void switchActiveAttemptForCompensationRequiresClosedPrevious() {}
@Test void pointEntriesUsePointSourceRefs() { /* POINT:USE:7, POINT:RESTORE:7, attemptId null */ }
@Test void providerNamedPointIsRejected() { /* GatewayProperties, RoutePolicyLoader 각각 */ }
```

- [ ] **Step 2: 실패 확인** — 해당 테스트 클래스 실행 → 컴파일 실패.
- [ ] **Step 3: 구현** — 기존 단일 Leg 호출부(`AttemptResultApplier.approve`·`cancel`)는 `CardLedgerEvidence.require` 뒤 `List.of(new LegLedger(...))`로 바꿔 동작을 유지한다. 취소 반영은 카드 Leg의 AUTHORIZE 원장을 `PaymentEntryRepository`에서 읽어 `LegLedger`를 만든다.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 `:test --rerun-tasks` PASS.
- [ ] **Step 5: 커밋** — "결제 도메인 다중 Leg 원장 검사와 RECOVERING".

---

### Task 6: 복합결제·포인트 단독 결제 TX1과 API (설계 §5.3 요청·TX1·단독, §5.8)

**Files:**
- Modify: `payment/api/PaymentRequest.java`(`authToken`의 `@NotBlank` 제거, `@Size(max=512)` 유지), `payment/api/PaymentController.java`, `payment/api/PaymentErrorHandler.java`, `payment/domain/PaymentErrorCode.java`(`INSUFFICIENT_POINTS`), `payment/application/PaymentPreparation.java`, `payment/application/PreparedPayment.java`, `payment/application/PaymentService.java`
- Modify (test): `payment/application/PaymentServiceIntegrationTest.java` — `pointLegIsNotSupportedYet`를 `pointOnlyWithoutAccountIsInsufficientPoints`로 바꾼다: 계정 없는 회원의 POINT 단독 결제 → `PaymentException(INSUFFICIENT_POINTS)`, 승인 호출 0, `payment` 0행(계획 리뷰 P2-2)
- Test: `src/test/java/com/paymentlab/payment/PointPaymentTest.java`(extends `RecoveryScenarios`), `payment/api/PaymentApiTest.java`

**Interfaces:**
- Consumes: `PointReservationService.reserve`, `.confirm`(Task 3), `Payment.markPaid`(Task 5), `PaymentEntry.pointUsed`.
- Produces:
  - Leg 조합 검증(`validatePhase1` 대체 `validateLegs`): `{CARD}`, `{CARD, POINT}`, `{POINT}`만 허용(순서 무관), 합계 = 주문 금액. 카드 Leg가 있으면 `authToken` 공백 불가 → `INVALID_REQUEST`
  - 복합 TX1: 기존 순서에서 라우팅 뒤, Attempt 저장 전에 `reserve(pointLeg.id(), order.memberId(), pointAmount)`. 예약이 계정·Lot 잠금을 기다릴 수 있으므로, 카드 Attempt(`authorizeSending`)와 복구 작업의 시각은 **예약이 끝난 뒤 다시 읽은 시각**을 쓴다(SENDING lease 10초가 잠금 대기로 줄지 않게, Task 6 Codex 리뷰). `InsufficientPointsException` → `PaymentException(INSUFFICIENT_POINTS)`(TX1 롤백)
  - 포인트 단독 TX1: 라우팅·Attempt·복구 작업 없이 Leg 저장 → reserve → confirm → `PaymentEntry.pointUsed` → `leg.approvePoint()` → `payment.markPaid` → 멱등 행. `confirm`이 `Blocked`면 `IllegalStateException`(같은 TX에서 만든 예약이라 불가능)
  - `PreparedPayment.completedLocally(long paymentId)` — `ownedByCaller=true`, `attemptId=null`. `PaymentService.pay`는 `attemptId == null`이면 결제사를 부르지 않고 현재 view를 돌려준다(201)
  - `PaymentErrorCode.INSUFFICIENT_POINTS` → HTTP 422, 메시지 "사용 가능한 포인트가 부족합니다"

- [ ] **Step 1: 실패 테스트** — `PointPaymentTest extends IntegrationTest`(적립은 `PointEarnService` 직접 호출)

이 Task에는 카드 결과 반영의 포인트 처리(Task 7)가 없다. 그래서 복합결제의 카드 결과는 `RecoveryScenarios`의 게이트웨이 스파이로 `Unknown`을 돌려 비최종(202, 예약 HELD)에서 멈춘 상태만 검증한다. 복합결제 201·PAID는 Task 7에서 검증한다(계획 리뷰 P2-1). 각 커밋의 전체 테스트가 다음 Task 코드 없이 통과해야 한다.

```java
@Test void pointOnlyPaymentIsPaidInOneTransaction() { /* 201 PAID, Mock 호출 0, USE 1, payment_entry AUTHORIZE 1 */ }
@Test void compositePaymentReservesBeforeCardCall() { /* 카드 Unknown → 202 UNKNOWN, reservation HELD, account (30,000, 20,000) (P-1 2단계) */ }
@Test void concurrentPointOnlyPaymentsReserveOnce() { /* T06: 10,000P, 8,000P 2건 동시 → 201 1건, 422 1건, available 2,000 */ }
@Test void concurrentCompositePaymentsReserveOnce() { /* T06': 두 요청 모두 카드 Unknown 고정. 먼저 예약한 건 202·HELD, 다른 건 422·카드 호출 0. 전체 승인 호출 1 */ }
@Test void memberWithoutAccountIs422WithoutRows() { /* Review Focus 3 */ }
@Test void insufficientPointsAllowsSameKeyRetry() { /* 422 → 적립 → 같은 키 201 */ }
@Test void spendableNotAvailableDecides() { /* P-8c 결제 수준: 2,001 → 422, 2,000 → 201 */ }
@Test void sameKeyReplayDuringUnknownDoesNotReserveAgain() { /* Review Focus 1 */ }
// PaymentApiTest
@Test void authTokenRequiredOnlyWithCardLeg() { /* Review Focus 5 */ }
@Test void legOrderDoesNotMatter() { /* 서로 다른 주문에 [CARD, POINT]와 [POINT, CARD], 카드 Unknown → 둘 다 202, 각 예약 1건 */ }
@Test void unsupportedLegCombinationsAre400() { /* [POINT, POINT], [CARD, CARD] */ }
```

T06·T06'은 `PointInvariants.check`로 끝낸다.

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PointPaymentTest' --tests '*PaymentApiTest'` → FAIL(400 `UNSUPPORTED_PAYMENT_METHOD`).
- [ ] **Step 3: 구현** — 위 Interfaces. 복합 TX1의 카드 Attempt·`AuthorizationRequest` 금액은 카드 Leg 금액이다.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS(이 시점에 카드 APPROVED가 오는 복합결제 테스트는 없다).
- [ ] **Step 5: 커밋** — "복합결제·포인트 단독 결제 TX1과 포인트 부족 422".

---

### Task 7: 카드 결과 반영 시 포인트 확정·해제 (설계 §5.3 반영 표)

**Files:**
- Create: `payment/application/PointLegSettlement.java`
- Modify: `payment/application/AttemptResultApplier.java`, `payment/infrastructure/PaymentLegRepository.java`(POINT Leg 잠금 조회)
- Test: `src/test/java/com/paymentlab/payment/CompositeResultTest.java`, `payment/application/AttemptResultApplierTest.java`

**Interfaces:**
- Consumes: `PointReservationService.confirm/release`, `Payment.markPaid`, `PaymentLeg.approvePoint/fail`.
- Produces:
  - `PointLegSettlement`(`@Component`, MANDATORY): `Optional<PaymentLeg> lockPointLeg(long paymentId)`(`PaymentLegRepository.findForUpdateByPaymentIdAndMethod(paymentId, POINT)`), `ConfirmResult confirm(Payment, PaymentLeg pointLeg, Instant)`(성공 시 `PaymentEntry.pointUsed` 저장·flush, `approvePoint`), `void release(Payment, PaymentLeg pointLeg, FailureEvidence, Instant)`(`PointReservationService.release(pointLeg.id(), payment.memberId(), pointLeg.amount(), now)` + `leg.fail`. `Skipped`여도 `leg.fail`은 하고, WARN `"카드 실패 반영 중 포인트 예약을 해제하지 못해 이상 예약으로 남깁니다: paymentId={}, legId={}, reason={}"`을 남긴다(금액 없음))
  - `AttemptResultApplier.approve(...)` 반환값 없음(최종 리뷰 L-2). 순서: 카드 Attempt SUCCEEDED·AUTHORIZE 원장·카드 Leg APPROVED → POINT Leg가 있으면 `confirm` → `Confirmed`면 `payment.markPaid(결제의 모든 Leg를 LegLedger로)`. `Blocked`는 이 Task에서 `IllegalStateException`(Task 9에서 보상으로 교체)
  - `decline`·`notSent`·`allRoutesNotSent`: 기존 처리 뒤 POINT Leg가 있으면 `PointLegSettlement.release(payment, pointLeg, 같은 근거, now)`
  - `unresolved`·`closeForFailover`: 포인트를 건드리지 않음

- [ ] **Step 1: 실패 테스트** — `CompositeResultTest extends RecoveryScenarios`

```java
@Test void approvedConfirmsPointsInSameTransaction() { /* P-1: (30,000, 0) → 예약 → 201 PAID (10,000, 0), USE 1, AUTHORIZE 원장 2건 합계 100,000 */ }
@Test void compositePaidRegardlessOfLegOrder() { /* Task 6에서 옮김: [POINT, CARD] 201 PAID */ }
@Test void concurrentCompositePaymentsEndWithOnePaid() { /* T06' 최종: 카드 APPROVED, 201 PAID 1건·422 1건, USE 1, 승인 호출 1 */ }
@Test void declineReleasesReservationWithoutUse() { /* T07 */ }
@Test void lostResponseKeepsHoldUntilNotFoundFinal() { /* T07': UNKNOWN 동안 HELD, 작업자 조회 NOT_FOUND_FINAL 뒤 RELEASED, FAILED */ }
@Test void lostResponseThenInquiryApprovedConfirms() { /* P-2 */ }
@Test void allRoutesNotSentReleases() {}
@Test void pointConfirmRollbackIsRetriedNotCompensated() { /* P-9: 첫 반영에서 PointLegSettlement.confirm 예외(@MockitoSpyBean) → 작업 재시도로 PAID, USE 1, RECOVERING 없음 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CompositeResultTest'` → FAIL(포인트 미확정, PAID 전이 예외).
- [ ] **Step 3: 구현** — 위 Interfaces. 복구 경로(`RecoveryApplier`)는 같은 `AttemptResultApplier`를 쓰므로 별도 수정 없이 동작해야 한다.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS.
- [ ] **Step 5: 커밋** — "카드 결과 반영 트랜잭션에서 포인트 확정·해제".

---

### Task 8: 복합·포인트 단독 결제 취소와 복원 (설계 §5.5, §5.6)

**Files:**
- Modify: `payment/application/CancelPreparation.java`, `payment/application/PreparedCancel.java`, `payment/application/CancelService.java`, `payment/application/AttemptResultApplier.java`(`cancel`), `payment/application/PointLegSettlement.java`
- Test: `src/test/java/com/paymentlab/payment/PointCancelTest.java`, `src/test/java/com/paymentlab/acceptance/PointAcceptanceTest.java`(T08b)

**Interfaces:**
- Consumes: `PointReservationService.restore`, `Payment.markCanceled`, `PaymentLeg.cancelPoint`, `PaymentEntry.pointRestored`.
- Produces:
  - `PointLegSettlement.restore(Payment, PaymentLeg pointLeg, Instant now) -> PaymentEntry` — `PointReservationService.restore(pointLeg.id(), payment.memberId(), pointLeg.amount())`(`RESTORED`·`ALREADY_RESTORED` 모두 진행, 근거 없는 RESTORED는 예외) 후 `PaymentEntry.pointRestored(legId, pointLeg.amount())` 저장·flush, `cancelPoint()`
  - `AttemptResultApplier.cancel(...)`: 카드 CANCEL 원장 → 카드 Leg CANCELED → POINT Leg가 있으면 `PointLegSettlement.restore(payment, pointLeg, now)` → `payment.markCanceled(결제의 모든 Leg를 LegLedger로)`. `cancelRejected`·`cancelNotProcessed`·`cancelUnresolved`는 포인트 무변경
  - `CancelPreparation.start`: Leg 구성이 `{CARD}`·`{CARD, POINT}`면 CARD Leg로 기존 취소 시작(POINT Leg는 APPROVED 유지), `{POINT}`면 같은 TX에서 `PointLegSettlement.restore(payment, pointLeg, now)` → `markCanceled` → 멱등 행 → `PreparedCancel.completedLocally(paymentId)`. `CANCEL_NOT_SUPPORTED`는 더 던지지 않는다(코드 유지)
  - `PreparedCancel.completedLocally(long paymentId)` — `ownedByCaller=true`, `cancelAttemptId=null`. `CancelService`는 이때 결제사를 부르지 않고 `CancelResultKind.CANCELED`로 응답
  - RECOVERING 결제 취소는 기존 `default` 분기로 409 `PAYMENT_NOT_CANCELABLE`

- [ ] **Step 1: 실패 테스트**

```java
// PointCancelTest
@Test void compositeCancelRestoresPointsWithCard() { /* P-1 4단계: (30,000, 0, 30,000), RESTORE 1, CANCEL 원장 2 */ }
@Test void rejectedCardCancelLeavesPointsUsed() {}
@Test void pointOnlyCancelIsImmediate() { /* P-5: 200 CANCELED, Mock 취소 0, 같은 키 재요청 200 */ }
@Test void concurrentPointOnlyCancelsRestoreOnce() { /* Review Focus 2 */ }
@Test void restoreRollbackKeepsCancelingAndRecovers() { /* P-10: 첫 취소 반영에서 restore 예외 → CANCELING, 카드 CANCEL 원장 0·RESTORE 0 → 작업자 조회로 CANCELED, Mock 취소 전송 1회, RESTORE 1, Leg별 CANCEL 1 */ }
@Test void reservedLotExpiredBeforeCancelIsExpiredOnRestore() { /* P-11: 예약 → UNKNOWN → Lot 만료 → 조회 APPROVED → USE 1·PAID → 취소 → RESTORE + EXPIRE */ }
@Test void recoveringPaymentCannotBeCanceled() { /* 상태를 SQL로 RECOVERING → 409 */ }
@Test void pointMutationsOfSameMemberDoNotDeadlock() { /* Review Focus 4: 같은 회원으로 예약(새 복합결제 TX1)·확정(다른 결제 카드 APPROVED 반영)·복원(또 다른 결제 취소)·적립을 CountDownLatch로 동시에 20회 반복 → 교착 예외 0, 모두 5초 안 완료, PointInvariants.check */ }
// PointAcceptanceTest
@Test void t08bLostCancelResponseRestoresExactlyOnce() { /* Mock 취소 응답 유실 장애 주입 → 202 CANCELING → 작업자 조회 → CANCELED, RESTORE 1, Mock 취소 기록 1, I-03·I-04 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PointCancelTest' --tests '*PointAcceptanceTest'` → FAIL(409 `CANCEL_NOT_SUPPORTED`).
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS.
- [ ] **Step 5: 커밋** — "복합·포인트 단독 결제 취소와 포인트 복원(T08b)".

---

### Task 9: 보상 시작 (설계 §5.7 영구 실패·처리 1~6)

**Files:**
- Create: `payment/application/CompensationPolicy.java`(`@ConfigurationProperties("payment.compensation")`, `maxAttempts` 기본 3, 허용 1~3 — 범위 밖이면 생성자에서 `IllegalArgumentException`으로 기동 실패, 메시지에 속성 경로만. 지연 `[0s, 5s, 15s]`, `delayBefore(int attemptNo) -> Duration`)
- Modify: `payment/application/AttemptResultApplier.java`, `payment/application/RecoveryScheduling.java`, `recovery/application/RecoveryTaskService.java`(스케줄링 구현), `recovery/domain/RecoveryTask.java`(`SEND_COMPENSATION_CANCEL` 상수·팩토리), `src/main/resources/application.yml`
- Test: `src/test/java/com/paymentlab/payment/CompensationStartTest.java`, `recovery/application/RecoverySchedulingTaskTypeTest.java`, `src/test/java/com/paymentlab/payment/application/CompensationPolicyTest.java`

**Interfaces:**
- Produces:
  - `RecoveryScheduling.SEND_COMPENSATION_CANCEL = "SEND_COMPENSATION_CANCEL"`(값 일치 단위 테스트), `scheduleInquiry`가 이 유형도 받는다
  - `AttemptResultApplier.approve`의 `Blocked(reason)` 분기: 카드 승인 기록은 유지 → `pointLeg.fail(POINT_CONFIRMATION_FAILED)` → `payment.startRecovering(now)` → `startCompensation(payment, cardLeg, now)` 후 반환. 포인트 행은 건드리지 않는다
  - `AttemptResultApplier.startCompensation(Payment, PaymentLeg cardLeg, Instant now)` (package-private): `PaymentAttempt.cancelSending(cardLeg.id(), 다음 attemptNo, 승인 결제사, UUID, cardLeg.amount(), now)` 저장 → `cardLeg.startCancel(attempt.id())` → `scheduleInquiry(attempt.id(), SEND_COMPENSATION_CANCEL, now, now)`
  - WARN 로그: `"카드 승인 후 포인트 확정 불가, 보상 취소를 시작합니다: paymentId={}, legId={}, reservationId={}, reason={}"`(금액 없음)
  - 요청 경로 응답: RECOVERING → 202

- [ ] **Step 1: 실패 테스트** — `CompensationStartTest extends RecoveryScenarios`(작업자는 끈 상태)

```java
@Test void consistentlyReleasedReservationStartsCompensation() { /* P-6 시작: 예약·계정·Lot reserved를 SQL로 정합 해제 → 카드 APPROVED 응답 → 202 RECOVERING, 카드 AUTHORIZE 1, 보상 Attempt SENDING, SEND 작업 PENDING, POINT Leg FAILED, USE 0, PointInvariants.check */ }
@Test void reservationAmountMismatchCommitsCardRecordAndCompensation() { /* P-6a: snapshot 주입 직후 == 반영 후, 다른 회원 check 통과, 트랜잭션 커밋 확인 */ }
@Test void allocationMismatchCommitsCardRecordAndCompensation() { /* P-6b */ }
// CompensationPolicyTest (단위)
@Test void maxAttemptsOutsideOneToThreeFailsStartup() { /* 0, 4 → 예외; 1, 3 허용 */ }
@Test void delaysAreZeroFiveFifteen() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CompensationStartTest'` → FAIL(`IllegalStateException`으로 롤백, 결제 SENDING 유지).
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS.
- [ ] **Step 5: 커밋** — "포인트 확정 불가 시 보상 취소 시작과 RECOVERING".

---

### Task 10: 보상 전송 작업자와 조회 경로의 RECOVERING 분기 (설계 §5.7 보상 전송·상한)

**Files:**
- Create: `recovery/application/CompensationCancelHandler.java`, `recovery/application/CompensationApplier.java`, `recovery/application/CompensationSendGuard.java`, `recovery/application/CompensationSend.java`, `recovery/application/SendPreparation.java`
- Modify: `recovery/application/RecoveryWorker.java`(`operationMatches`: SEND → CANCEL, 로그 라벨 "보상 취소"), `recovery/application/CancellationRecoveryApplier.java`, `recovery/domain/RecoveryTask.java`(`park(RecoveryOutcome, Instant)`), `recovery/domain/RecoveryOutcome.java`(`COMPENSATION_REJECTED`, `COMPENSATION_EXHAUSTED`), `payment/application/AttemptResultApplier.java`
- Test: `src/test/java/com/paymentlab/recovery/application/CompensationRecoveryTest.java`, `recovery/domain/RecoveryTaskTest.java`

**Interfaces:**
- Consumes: Task 9의 `startCompensation`, `CompensationPolicy`, 기존 `RecoveryLocker`, `RecoveryGuard`.
- Produces:
  - `sealed interface CompensationSend { record Sent(CancelResult result); record Skipped(RecoveryGuard.Discard discard); }`
  - `sealed interface SendPreparation { record Ready(CancellationRequest request); record Rejected(RecoveryGuard.Discard discard); }`(recovery.application), `CompensationSendGuard.prepare(ClaimedTask) -> SendPreparation`. 짧은 트랜잭션(READ_COMMITTED)에서 `RecoveryLocker.lock(claimed)`로 Payment → CARD Leg → Attempt → 작업을 잠그고 `RecoveryGuard.check(..., Set.of(RECOVERING), Set.of(CANCELING))`로 선점(version·owner), 작업 유형·operation, 활성 Attempt 소속, Payment RECOVERING·Leg CANCELING을 검사한다. 추가로 Attempt가 CANCEL·**SENDING**이어야 한다(UNKNOWN이면 이미 조회 경로 대상이라 `ATTEMPT_RESOLVED`와 같은 실패로 버린다). 원승인 extTxId는 `findAuthorizationReferenceByLegId`로 다시 읽어 선점 값과 같아야 한다(`REQUEST_MISMATCH`). 요청은 잠근 Attempt의 결제사·`merchantRequestId`·금액·`createdAt`과 다시 읽은 원승인 extTxId로 만든다(선점 정보로 만들지 않는다). 트랜잭션이 끝난 뒤에만 전송한다(계획 리뷰 P1-1)
  - `CompensationCancelHandler implements RecoveryHandler<CompensationSend>`: `taskType()` = `SEND_COMPENSATION_CANCEL`. `inquire(claimed)` = `guard.prepare(claimed)`가 `Rejected`면 전송 없이 `Skipped(discard)`, `Ready`면 `Sent(gateway.cancel(request))`(회로 검사 없음). `apply`: `Skipped`면 정상 경합(`Discard.race`)은 빈 값, 데이터 불일치(`Discard.failure`)는 그 `ApplyFailure`를 돌려준다(기존 작업자가 기록·격리). `Sent`면 `CompensationApplier.apply`
  - `ClaimedTask`에 `Money amount`를 더하지 않는다(요청은 가드가 잠근 행으로 만든다). 이전 판의 `ClaimedTask` 변경은 취소한다
  - `CompensationApplier.apply(ClaimedTask, Sent) -> Optional<ApplyFailure>`(READ_COMMITTED): 가드와 같은 검사를 반영 시점에 다시 한다(SENDING 대신 SENDING·UNKNOWN 허용, 기존 `RecoveryGuard` 규칙). 결과별:
    - `Canceled`(금액 일치) → `AttemptResultApplier.compensated(payment, cardLeg, attempt, cancelExtTxId, now)`(카드 CANCEL 원장, Leg CANCELED, Payment FAILED(`COMPENSATED`)) + 작업 complete
    - `Rejected`(금액 일치) → `AttemptResultApplier.compensationRejected(...)`(Attempt REJECTED, Leg `restoreApproved`, Payment RECOVERING 유지) + `task.park(COMPENSATION_REJECTED, now)` + WARN
    - `Unknown`·금액 불일치 → `cancelUnresolved(..., nextCheckAt = now + 5s)` + SEND 작업 complete + `scheduleInquiry(attemptId, INQUIRE_CANCELLATION, nextCheckAt, now)`. 설계의 "작업 유형을 바꾼다"를 `uk_recovery_task_attempt_type` 때문에 "SEND 작업 DONE + 같은 Attempt의 조회 작업 생성"으로 구현한다(동작 동일). 세 변경은 한 반영 트랜잭션이라 함께 커밋되거나 함께 롤백된다
  - `CancellationRecoveryApplier`: OPEN_PAYMENT에 RECOVERING 추가. Payment가 RECOVERING이면 `Canceled` → `compensated`, `Rejected` → `compensationRejected` + park, `NotFoundFinal`(WINDOWED) → `AttemptResultApplier.compensationNotProcessed(payment, cardLeg, attempt, now) -> CompensationRetry`; 나머지(NotFound·Pending·Failed·Conflict·금액 불일치)는 기존 재예약
  - `sealed interface CompensationRetry { record Scheduled(long attemptId); record Exhausted(); }` — `compensationNotProcessed`: Attempt NOT_SENT(`CONFIRMED_NOT_PROCESSED`) → CARD Leg의 CANCEL Attempt 수 < `maxAttempts`면 새 Attempt + `switchActiveAttemptForCompensation` + `scheduleInquiry(new, SEND_COMPENSATION_CANCEL, now + delay[n], now)` → `Scheduled`; 아니면 `Exhausted`(호출자가 `task.park(COMPENSATION_EXHAUSTED)` + WARN). 조회 작업 자신은 `Scheduled`면 complete
  - `RecoveryTask.park(RecoveryOutcome outcome, Instant now)` — PENDING(선점 중) → PARKED, `parked_at`·`last_outcome` 기록

- [ ] **Step 1: 실패 테스트** — `CompensationRecoveryTest extends RecoveryScenarios`(Task 9 시작 상태에서 작업자 `runOnce`)

```java
@Test void compensationCancelSucceedsAndPaymentFails() { /* P-6 끝: FAILED, 카드 AUTHORIZE·CANCEL 각 1, Mock 취소 1, USE 0, 포인트 행 불변 */ }
@Test void directRejectionParksWithoutResend() { /* P-6': Attempt REJECTED, Leg APPROVED, RECOVERING, PARKED(COMPENSATION_REJECTED), runOnce 반복해도 Mock 취소 1, 같은 주문 새 결제 409 */ }
@Test void lostSendResponseThenInquiryRejectedParks() { /* P-6'': SEND 응답 유실 → INQUIRE_CANCELLATION 생성 → 조회 REJECTED → PARKED, Mock 취소 1 */ }
@Test void lostSendResponseThenInquiryCanceledFails() { /* P-7: 전송 1회, 조회 후 FAILED */ }
@Test void repeatedNotProcessedIsCappedAtThreeAttempts() { /* P-7a: 매번 이전 Attempt NOT_SENT·새 merchantRequestId, 2·3번째 전송 시각이 닫은 시각+5s·+15s 이후, 3번째 뒤 새 Attempt 0·전송 0, PARKED(COMPENSATION_EXHAUSTED) */ }
@Test void pendingAndNotFoundDoNotCreateNewAttempt() { /* P-7a 후반 */ }
@Test void maxAttemptsOneParksAfterFirstNotProcessed() { /* payment.compensation.max-attempts=1: 전송 1, 확정 미처리 뒤 새 Attempt 0, PARKED(COMPENSATION_EXHAUSTED) */ }
// 전송 직전 가드 (계획 리뷰 P1-1): 모두 Mock 취소 호출 0
@Test void sendSkippedWhenPaymentNotRecovering() { /* SQL로 Payment를 FAILED → 실패 기록(PAYMENT_OR_LEG_NOT_OPEN) */ }
@Test void sendSkippedWhenAttemptNotActive() { /* Leg 활성 Attempt를 다른 ID로 → MEMBERSHIP_MISMATCH */ }
@Test void sendSkippedWhenAttemptAlreadyResolved() { /* Attempt REJECTED·UNKNOWN 각각 → ATTEMPT_RESOLVED */ }
@Test void sendSkippedWhenLeaseLost() { /* 선점 뒤 다른 owner로 재선점 → 정상 경합, 실패 기록 없음 */ }
@Test void sendTaskLinkedToCustomerCancelAttemptIsNotSent() { /* PAID→CANCELING 일반 취소 Attempt에 SEND 작업을 SQL로 연결 → PAYMENT_OR_LEG_NOT_OPEN, 전송 0 */ }
// 전송 뒤 장애 (계획 리뷰 P2-4)
@Test void applyRollbackAfterSuccessfulCancelResendsSameRequest() { /* 첫 반영 예외(@MockitoSpyBean) → 재선점 후 같은 Attempt·같은 cancelRequestId로 재전송, Mock 취소 HTTP 2·실제 취소 기록 1, 카드 CANCEL 원장 1, FAILED */ }
@Test void leaseExpiryAfterSendAllowsResendWithoutDoubleEffect() { /* 전송 후 반영 전 lease 만료 → 다른 owner 재선점·전송 → Mock 실제 취소 1, CANCEL 원장 1 */ }
@Test void lateResultOfPreviousWorkerIsDiscarded() { /* 이전 작업자 반영이 VERSION/OWNER 변경으로 버려지고 새 선점자 결과가 남음, 원장 중복 없음 */ }
@Test void failureBetweenSendCompletionAndInquiryCreationRollsBackBoth() { /* Unknown 반영 중 scheduleInquiry 예외 → SEND 작업 DONE 아님(재시도 가능), 조회 작업 0, Attempt SENDING */ }
// RecoveryTaskTest
@Test void parkRecordsOutcomeAndTime() {}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CompensationRecoveryTest'` → FAIL(SEND 작업 처리기 없음 → `TASK_OPERATION_MISMATCH`).
- [ ] **Step 3: 구현** — 위 Interfaces. 처리기 등록은 기존 핸들러처럼 빈 목록 주입(`RecoveryWorkerRegistrationTest`가 세 유형을 확인하도록 갱신). "Mock 실제 취소 기록"은 Mock의 취소 판정 행 수(요청 ID 기준), "HTTP 호출"은 `stats().cancelCalls()`로 구분한다.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS.
- [ ] **Step 5: 커밋** — "보상 취소 전송 작업과 시도 상한".

---

### Task 11: 운영자 재시도 제한 (설계 §5.7 운영자 재시도, 리뷰 P1-2)

**Files:**
- Modify: `ops/application/OpsRecoveryTaskService.java`, `ops/application/OpsErrorCode.java`(`OPS_RETRY_NOT_ALLOWED`), `ops/api/OpsErrorHandler.java`(409), `ops/infrastructure/AttemptPaymentLookup.java`
- Test: `ops/api/OpsRecoveryTaskApiTest.java`, `recovery/application/CompensationRecoveryTest.java`

**Interfaces:**
- Produces:
  - `AttemptPaymentLookup.attemptStatus(long attemptId) -> Optional<AttemptStatus>` (잠그지 않는 조회)
  - `OpsRecoveryTaskService.retry`: 작업 잠금 뒤 `retryNow` 전에 `SEND_COMPENSATION_CANCEL`이거나 Attempt가 SUCCEEDED·REJECTED·NOT_SENT면 `OpsException(OPS_RETRY_NOT_ALLOWED)`(작업·감사 로그 무변경)

- [ ] **Step 1: 실패 테스트**

```java
@Test void retryOfCompensationSendTaskIs409() { /* P-6'·P-7a의 PARKED 작업 → 409, 상태 PARKED 유지, 감사 로그 0 */ }
@Test void retryOfInquiryTaskWithResolvedAttemptIs409() { /* P-6'': 조회 작업이지만 Attempt REJECTED → 409 */ }
@Test void retryOfOpenInquiryTaskStillWorks() { /* 기존 2b 동작: SENDING·UNKNOWN Attempt의 PARKED 조회 작업 → 200 PENDING */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*OpsRecoveryTaskApiTest'` → FAIL(200).
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — 위 테스트와 전체 테스트 PASS.
- [ ] **Step 5: 커밋** — "보상 작업과 종료된 Attempt 작업의 운영자 재시도 거부".

---

### Task 12: 인수 테스트 정리와 문서 (설계 §6, §8)

**Files:**
- Modify: `src/test/java/com/paymentlab/acceptance/PointAcceptanceTest.java`(T06·T07을 API 경유 시나리오로 추가해 T06·T07·T08b를 한 파일에 둔다)
- Modify: `docs/spec/decisions.md`, `README.md`

- [ ] **Step 1: 인수 테스트** — `t06ConcurrentPointUseKeepsAvailableNonNegative`, `t07CardDeclineAfterReservationLeavesNoUse`를 HTTP(MockMvc)로 작성하고 `PointInvariants.check`로 끝낸다. 실행: `./gradlew --offline :test --tests '*PointAcceptanceTest'` PASS.
- [ ] **Step 2: decisions.md** — "HTTP 응답 코드" 표에서 `CANCEL_NOT_SUPPORTED` 행 삭제, `INSUFFICIENT_POINTS` 422·RECOVERING 취소 409·운영 재시도 409 추가. "Phase 3 포인트 결정" 절에 설계 §8 목록(접근 방식, 원장 참조 표와 `POINT` 예약어, 예약 TTL 미사용, 복원·즉시 만료, 보상 정의와 "복구는 조회만"의 첫 예외, 리뷰 반영 정책 6개, V6/V7 분리, SEND→조회 전환을 작업 교체로 구현한 것)을 적는다. T08 분할 절의 T08b를 "Phase 3에서 검증"으로 갱신.
- [ ] **Step 3: README** — "포인트" 절: 적립·잔액 조회 운영 API 예시(curl)와 응답 코드(201·200·409 `EARN_REF_CONFLICT`·422 `POINT_BALANCE_LIMIT_EXCEEDED`·400, 회원 ID 양수), `available`과 `spendable`의 차이, 만료 배치 미구현. "포인트 이상 예약 대조" 절: 식별 SQL(아래)과 절차(결제사·원장 대조 후 Phase 4 정정 대상으로 기록, 수기 수정 금지). "보상 취소" 절: RECOVERING 의미, PARKED 사유 `COMPENSATION_REJECTED`·`COMPENSATION_EXHAUSTED`, 운영 재시도 409.

```sql
SELECT r.id AS reservation_id, r.member_id, l.payment_id, p.status
FROM point_reservation r
JOIN payment_leg l ON l.id = r.leg_id
JOIN payment p ON p.id = l.payment_id
WHERE r.status = 'HELD' AND l.status = 'FAILED';
```

- [ ] **Step 4: 전체 확인** — `./gradlew --offline :test --rerun-tasks` PASS.
- [ ] **Step 5: 커밋** — "Phase 3 인수 테스트와 결정 기록·README".
