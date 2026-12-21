# Phase 3 설계 — 포인트 원장과 복합결제

2026-12-22 · 기준 문서: `~/Downloads/올리브영_통합결제플랫폼_아키텍처_제안서.pdf` p.4(I-04), p.7·8·9(상태·트랜잭션·복구), p.11(POINT LEDGER), p.12(CANCEL), p.18(T06·T07·T08), p.19(Phase 3)

## 1. 목적과 위치

이 프로젝트는 포트폴리오다. PDF p.11의 문장 "포인트는 할인 정책이 아니라 사용 가능한 고객 자산이다. 잔액은 원장의 조회용 합계이며, 예약은 아직 확정 거래가 아니다"를 코드와 동시성·장애 테스트로 증명하는 것이 Phase 3의 목적이다. 카드 승인이 외부에서 미확정인 동안 포인트는 **예약**으로만 묶여 있고, 카드 결과가 확정되는 바로 그 로컬 트랜잭션에서 **사용 확정(USE) 또는 해제**된다(PDF p.8 "포인트 원장과 결제 상태는 로컬 트랜잭션에서 함께 확정").

| 단계 | 내용 | 검증 |
|---|---|---|
| Phase 1·2 (완료) | 카드 결제 코어, 복구, 취소, 라우팅·CB | T01~T05, T08a |
| **Phase 3 (이 문서)** | 포인트 계정·Lot·원장·예약, 복합결제(카드+포인트), 포인트 단독 결제, 전액 취소 복원, 보상 취소 | T06, T07, T08b |

## 2. 목표 · 비목표 · 반목표

**목표**
- PDF p.11의 테이블 5개(`point_account`, `point_lot`, `point_ledger`, `point_reservation`, `point_reservation_lot`)를 만든다.
- 결제 요청이 `CARD` 1개 + `POINT` 1개, 또는 `POINT` 단독을 받는다.
- 포인트는 TX1에서 예약하고, 카드 결과를 반영하는 트랜잭션에서 확정(USE)하거나 해제한다. 포인트 단독 결제는 외부 호출 없이 트랜잭션 하나로 PAID다.
- 전액 취소 시 카드 취소가 확정되는 트랜잭션에서 포인트를 원래 Lot으로 복원(RESTORE)한다. 포인트 단독 결제 취소는 트랜잭션 하나로 CANCELED다.
- 카드 승인이 확정됐는데 포인트 예약을 확정할 수 없는 경우 카드 보상 취소를 만들고, 결제는 RECOVERING을 거쳐 FAILED가 된다(PDF p.12 "복합결제의 보상 순서").
- 운영 API로 포인트를 적립(EARN)하고 잔액을 조회한다.
- T06, T07, T08b와 I-04 검사를 인수 테스트로 검증한다.
- (선행) 2b·2c에서 이월된 M-6 FK 판단을 정리한다(5.10).

**비목표**
- 만료 배치(EXPIRE 일괄 처리). 만료 시각이 지난 Lot은 예약 대상에서 빠지기만 하고 잔액은 배치가 생길 때까지 남는다(5.2).
- 예약 TTL 자동 해제 작업. 모든 예약은 결제가 최종 상태가 될 때 함께 정리되므로 Phase 3에서는 필요하지 않다(5.4).
- 부분 취소, 상품별 할인 안분, 환불 배분 순서(PDF p.12 "미구현").
- 외부 포인트(예약 기능 없는 외부 자산). PDF p.11 "본 MVP는 내부 포인트만".
- 고객용 잔액 조회 API와 인증. 잔액 조회는 운영 API만 둔다.
- 카드 2개, 포인트 2개 같은 수단 중복(`uk_payment_leg_payment_method`가 이미 막는다).

**반목표 (기능이 동작해도 이것이 생기면 실패다)**
- 사용 가능 잔액이 음수가 되는 것(I-04). 동시 요청 두 건이 같은 잔액을 둘 다 예약하는 것(T06).
- 카드가 UNKNOWN인 동안 포인트 예약이 풀리는 것(PDF p.11 "카드 UNKNOWN인 동안 TTL만으로 해제하지 않는다"). 풀린 뒤 카드가 승인으로 확정되면 사용할 포인트가 없다.
- 카드 거절·미처리 확정인데 USE 원장이 남는 것(T07).
- 응답 유실·재조회·반영 재시도 때문에 USE 또는 RESTORE가 두 번 기록되는 것(I-05, T08b).
- DB 롤백이나 상태 값 수정만으로 "카드 보상 취소 완료"로 보는 것(PDF p.12 "주의").

## 3. 제약 (Phase 1·2에서 이어짐)

- 불변식 I-01~I-06을 그대로 지킨다. Phase 3에서 새로 검증하는 것은 I-04다. I-02는 Leg가 여러 개인 경우로 넓어진다.
- 2a 순서 원칙: TX1(시도 SENDING + 복구 작업 커밋) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영). 포인트는 외부 호출이 없으므로 TX1·TX2 안에서만 바뀐다.
- 잠금 순서: 결제 쪽 행(`orders` 또는 `payment` → `payment_leg` → `payment_attempt`, 복구 경로는 `recovery_task`까지)을 먼저 잡고, 포인트는 그 뒤에 `point_reservation` → `point_account` → `point_lot`(ID 오름차순)으로 잡는다. 포인트 행을 먼저 잡고 결제 쪽 행을 잡는 경로는 만들지 않는다. 복구 반영 경로(`RecoveryLocker`)는 작업 행 뒤에 POINT Leg·예약을 잡고, 요청 경로 TX2는 포인트를 확정한 뒤 작업 행을 잡아 두 경로의 순서가 다르다. 같은 결제의 두 경로는 Payment 행 잠금으로 먼저 직렬화되므로 교착이 생기지 않는다(설계자 판단, 빌더 점검 반영).
- 패키지 의존: `payment` → `point`는 허용한다. `point`는 `payment`, `recovery`, `ops`를 import하지 않는다. `payment`는 지금처럼 `recovery`, `ops`를 import하지 않는다.
- 금액은 `Money`(0 이상)다. 원장의 부호 있는 `delta`는 DB 컬럼에만 두고, 도메인은 `action` + `Money`로 다룬다(5.1).
- 기존 API 계약을 깨지 않는다. 카드 단독 결제의 요청·응답·멱등 해시는 그대로다.

## 4. 접근 방식

| 방식 | 동작 | 판단 |
|---|---|---|
| **① 같은 트랜잭션 (채택)** | TX1에서 예약하고, 카드 결과 반영 트랜잭션(요청 경로 TX2 또는 복구 작업자)에서 확정·해제·복원한다. 실패하면 트랜잭션 전체가 롤백되고 기존 복구 작업이 재시도한다 | PDF p.8을 그대로 따른다. 2a·2b의 복구·반영 실패 격리를 재사용하고 상태 수가 가장 적다 |
| ② 포인트 단계 분리 | 카드 TX2와 별도의 트랜잭션에서 포인트를 확정·복원하고, 실패는 새 작업 유형(`CONFIRM_POINT`, `RESTORE_POINT`)으로 복구한다 | 배제. "PAID인데 포인트 미확정" 같은 중간 상태가 생겨 I-02·응답 코드·조회 응답이 모두 복잡해진다 |
| ③ 포인트를 외부 포트 뒤에 둠 | 포인트를 Mock 결제사처럼 어댑터 뒤에 둔다 | 배제. PDF가 내부 포인트로 한정했고, 예약의 이점(로컬 확정)을 버린다 |

PDF p.12의 "카드 취소 성공 + 포인트 복원 실패 → CANCELING 유지, 복구 작업 예약"은 ①에서도 성립한다. 복원이 실패하면 취소 반영 트랜잭션이 롤백되어 결제가 CANCELING에 남는다. 이후 기존 `INQUIRE_CANCELLATION` 작업이 다시 조회해 반영을 재시도한다.

사용자 결정(2026-12-22): 범위는 B(핵심 정합성 + 보상, 만료 배치 이월), 구현은 방식 ①.

## 5. 설계

### 5.1 스키마 (V6)

PDF p.11의 표를 따른다. 식별자 문자열 컬럼은 기존처럼 `utf8mb4_0900_bin`이다.

| 테이블 | 컬럼 / 제약 |
|---|---|
| `point_account` | PK `member_id`, `balance`, `reserved`, `version`, `created_at`, `updated_at`. `CHECK (balance >= reserved AND reserved >= 0)` |
| `point_lot` | PK `id`, `member_id`, `earn_ref`(VARCHAR 64, U), `earned_amount`, `remaining`, `reserved`, `expires_at`, `created_at`. `CHECK (earned_amount > 0 AND remaining >= reserved AND reserved >= 0 AND remaining <= earned_amount)`, 인덱스 `(member_id, expires_at, id)` |
| `point_ledger` | PK `id`, `member_id`, `action`(EARN/USE/RESTORE/EXPIRE), `delta`(부호 있는 BIGINT, 0 아님), `ref_type`, `ref_id`(VARCHAR 64), `created_at`. `U(ref_type, ref_id, action)`, 인덱스 `(member_id, created_at)` |
| `point_reservation` | PK `id`, `leg_id` U, `member_id`, `amount`, `status`(HELD/CONFIRMED/RELEASED/RESTORED), `expires_at`, `version`, `created_at`, `updated_at`. FK `leg_id → payment_leg` |
| `point_reservation_lot` | PK `id`, `reservation_id`, `lot_id`, `amount`. `U(reservation_id, lot_id)`, FK 두 개 |

- **잔액의 의미(I-04)**: `point_account.balance` = 그 회원 `point_ledger.delta`의 합, `point_account.reserved` = HELD 예약 금액의 합, 사용 가능 = `balance - reserved ≥ 0`. 계정 행은 조회용 합계이며, 원장 기록과 같은 트랜잭션에서만 바꾼다.
- **Lot 합계**: 한 회원의 `Σ lot.remaining = balance`, `Σ lot.reserved = reserved`. 인수 테스트의 I-04 검사 도우미가 이 네 등식을 함께 확인한다.
- **원장 부호**: EARN·RESTORE는 양수, USE·EXPIRE는 음수다. 도메인은 `PointLedgerEntry.use(Money)`처럼 `action`과 `Money`로 만들고, 부호는 엔티티가 DB 값을 만들 때 붙인다.
- **원장 참조**:

| action | `ref_type` | `ref_id` | 근거 |
|---|---|---|---|
| EARN | `EARN` | 운영 요청의 `earnRef` | 같은 적립 요청 재전송 시 1회만 반영. Lot은 `point_lot.earn_ref`로 찾는다 |
| USE | `PAYMENT_LEG` | POINT Leg ID | Leg당 사용 1회 |
| RESTORE | `PAYMENT_LEG` | POINT Leg ID | Leg당 복원 1회(T08b) |
| EXPIRE | `RESTORE_LOT` | `point_reservation_lot.id` | 복원한 Lot이 이미 만료된 경우의 즉시 만료(5.6) |

- **`payment_entry` 연결**: POINT Leg도 `payment_entry`를 남긴다. 그래야 I-02(순승인 합계 = 결제액)와 I-03을 카드와 같은 원장으로 검증할 수 있다. `attempt_id`는 NULL이고, `source_ref`는 `POINT:USE:<legId>`, `POINT:RESTORE:<legId>`다. `POINT`는 `CANCEL`처럼 결제사 이름 예약어가 된다(`RoutePolicyLoader`·설정 검증에 추가). 기존 `U(leg_id, action)`은 POINT Leg에도 그대로 맞는다(AUTHORIZE 1, CANCEL 1).
- `payment.status`에 `RECOVERING`을 추가한다(5.7). 컬럼은 VARCHAR라 값만 늘어난다.
- `recovery_task.task_type`에 `SEND_COMPENSATION_CANCEL`을 추가한다(5.7).

### 5.2 Lot 배분 (예약)

PDF p.11 "account 행 잠금 후 사용 가능 잔액 검증. 만료 예정일이 가까운 Lot부터 예약한다. Lot은 ID 순서로 잠금 획득 후 정책 순서대로 배분한다."

1. `point_account`를 `FOR UPDATE`로 잠근다. 행이 없거나 `balance - reserved < 요청액`이면 `INSUFFICIENT_POINTS`(5.8).
2. 그 회원의 `expires_at > now AND remaining - reserved > 0`인 Lot을 **ID 오름차순** `FOR UPDATE`로 잠근다.
3. 메모리에서 `(expires_at, id)` 오름차순으로 정렬해 앞에서부터 배분한다.
4. 유효 Lot의 가용 합계가 요청액보다 작으면 `INSUFFICIENT_POINTS`다. 계정의 사용 가능 잔액은 충분해도, 만료가 지난 Lot의 잔액은 배치 전까지 `balance`에 남아 있기 때문이다.
5. `point_reservation`(HELD)과 `point_reservation_lot` 행을 만들고, Lot과 계정의 `reserved`를 늘린다.

계정 행 잠금이 같은 회원의 예약을 직렬화하므로 T06의 경쟁은 2단계 전에 정리된다. Lot 잠금은 계정 잠금 아래에서만 일어난다.

### 5.3 결제 흐름

**요청**: `legs`에 `{method: POINT, amount}`를 허용한다. 허용하는 조합은 `[CARD]`, `[CARD, POINT]`, `[POINT]`이고 그 밖은 400 `UNSUPPORTED_PAYMENT_METHOD`다. `authToken`은 CARD Leg가 있을 때만 필수다. 포인트 단독이면 생략할 수 있고, 보내더라도 무시한다. 멱등 해시는 지금처럼 Leg 목록(수단·금액)을 포함하므로 바뀌지 않는다.

**복합결제 TX1** (`PaymentPreparation.prepareAndClaim`): 주문 잠금 → 멱등 조회 → 검증 → 활성 결제 검사 → 라우팅(후보가 없으면 503) → 결제·CARD Leg·POINT Leg 저장 → **포인트 예약(5.2)** → 카드 Attempt SENDING + 복구 작업 → 멱등 행 저장. 예약이 실패하면 TX1 전체가 롤백되어 결제·멱등 행이 남지 않는다. 그래서 같은 키로 다시 요청할 수 있다(503과 같은 방식). 예약을 라우팅 뒤에 두는 이유는, 결제사가 없으면 포인트 행을 잠그지 않고 바로 끝내기 위해서다.

**카드 결과 반영** (`AttemptResultApplier`, 요청 경로 TX2와 복구 작업자 공용):

| 카드 결과 | 포인트 처리 | Leg·Payment |
|---|---|---|
| `approve` | 예약 HELD → CONFIRMED. Lot·계정의 `reserved`와 `remaining`/`balance`를 줄이고, `point_ledger` USE, `payment_entry` AUTHORIZE(`POINT:USE:<legId>`) | CARD·POINT Leg APPROVED, Payment PAID(모든 Leg 순승인 합 = 결제액 검증) |
| `decline`, `notSent`, `allRoutesNotSent` | 예약 HELD → RELEASED. `reserved`만 되돌리고 원장 없음(T07) | 두 Leg FAILED, Payment FAILED(같은 근거) |
| `unresolved` | 아무것도 하지 않음. 예약 HELD 유지 | 기존대로 UNKNOWN |
| `closeForFailover` | 아무것도 하지 않음 | 기존대로 PROCESSING |

`approve`에서 예약을 확정할 수 없으면(5.7) 예외로 롤백하지 않고 보상 경로로 간다. 확정 중에 일어난 DB 오류·잠금 대기 초과 같은 일시 오류는 기존대로 반영 트랜잭션 롤백 → 작업 재시도다. PDF p.9의 "우선 포인트 확정 재시도"가 이것이다.

**포인트 단독 결제**: TX1 하나에서 결제·POINT Leg 저장 → 예약 → 즉시 확정(USE) → Leg APPROVED → Payment PAID → 멱등 행 저장. 라우팅·Attempt·복구 작업은 없다. 응답은 201 PAID다. 예약을 거쳐 곧바로 확정하는 이유는 복합결제와 같은 테이블 흐름(예약 → 확정)과 같은 검사를 쓰기 위해서다.

`Payment.markPaid`는 지금 Leg 하나를 받는다. 결제의 모든 Leg가 APPROVED이고 각 Leg의 AUTHORIZE 원장 합이 결제액과 같은지 확인하는 형태로 넓힌다.

### 5.4 예약의 수명

- 예약은 결제가 최종 상태(PAID·FAILED)가 되거나 보상이 끝날 때 함께 정리된다. 카드가 UNKNOWN·SENDING인 동안 예약은 HELD로 남고, 복구 작업이 카드 결과를 확정할 때 5.3 표대로 처리된다.
- `expires_at`은 PDF 컬럼을 따라 저장한다(예약 시각 + 30분, 프로젝트 선택값). 다만 Phase 3에는 이 값으로 예약을 해제하는 작업이 없다. 30분이 지나도 HELD인 예약은 카드 복구의 30분 알림과 같은 시점에 드러난다. TTL 해제 작업은 결제와 연결되지 않은 예약이 생길 수 있을 때(외부 주문 서비스 분리 등) 다시 본다(9절).

### 5.5 취소 흐름

- `CancelPreparation`의 "카드 단일 결제만" 검사를 없애고, 409 `CANCEL_NOT_SUPPORTED`는 더 쓰지 않는다(오류 코드는 남겨 둔다).
- **복합결제 취소**: 취소 TX1은 지금처럼 CARD Leg에 취소 Attempt를 만들고 Payment·CARD Leg를 CANCELING으로 바꾼다. POINT Leg는 APPROVED를 유지한다. 원거래 결제사 회로 검사(503)도 그대로다.
- **취소 결과 반영** (`AttemptResultApplier.cancel`): 카드 취소 원장 기록 → CARD Leg CANCELED → **포인트 복원(5.6)** → POINT Leg CANCELED(APPROVED → CANCELED 직접 전이) → Payment CANCELED(모든 Leg 순결제액 0 검증, I-03). 거절·미처리 확정(`cancelRejected`, `cancelNotProcessed`)은 포인트를 건드리지 않고 PAID로 돌아간다. 미확정(`cancelUnresolved`)도 건드리지 않는다.
- **T08b**: 카드 취소 응답이 유실되면 CANCELING이 유지되고, `INQUIRE_CANCELLATION` 작업이 조회해 CANCELED와 복원을 함께 반영한다. 복원은 원장 `U(PAYMENT_LEG, legId, RESTORE)`, 예약 상태 검사(CONFIRMED에서만 RESTORED로), `payment_entry U(leg_id, CANCEL)`로 세 겹 방어되어 정확히 1회다.
- **포인트 단독 결제 취소**: 취소 TX 하나에서 복원 → POINT Leg CANCELED → Payment CANCELED → 멱등 행 저장, 200. 회로 검사와 Attempt는 없다. 같은 키 재요청은 기존 규칙대로 현재 상태(200)다.

### 5.6 복원 (RESTORE)

PDF p.11 "MVP 복원은 원래 Lot을 복원하며, 기존 유효기간 경과 시 조정 거래로 즉시 만료 처리하는 가상 정책을 채택한다."

1. 예약을 잠그고 CONFIRMED인지 확인한다. 이미 RESTORED면 아무것도 하지 않는다(재진입 방어). 그 밖의 상태면 불변식 위반 예외다.
2. 계정, `point_reservation_lot`의 Lot들을 ID 오름차순으로 잠근다.
3. 각 Lot의 `remaining`을 배분액만큼 늘리고 계정 `balance`를 예약 금액만큼 늘린다. `point_ledger` RESTORE(+금액) 1건을 기록한다.
4. 복원한 Lot 중 `expires_at <= now`인 것은 같은 트랜잭션에서 그 배분액을 즉시 만료한다. Lot `remaining`과 계정 `balance`를 줄이고, `point_ledger` EXPIRE(−배분액, `ref_type = RESTORE_LOT`)를 기록한다.
5. 예약 CONFIRMED → RESTORED. `payment_entry` CANCEL(`POINT:RESTORE:<legId>`, 예약 금액).

`payment_entry`의 CANCEL 금액은 고객에게 돌려준 결제 수단 금액(예약 금액 전체)이다. 4단계의 즉시 만료는 포인트 원장 안의 일로만 남는다. 결제의 순결제액은 0이 되고(I-03), 포인트 쪽은 RESTORE와 EXPIRE가 따로 보인다.

### 5.7 보상 취소 (카드 승인 후 포인트 확정 불가)

PDF p.12 "카드 승인 성공 후 포인트 확정 처리에서 영구 실패: 카드 취소를 별도 보상 시도로 생성하고 결과 확인 → 포인트 예약 해제 → FAILED. 보상 취소가 미확정이면 RECOVERING을 유지한다."

**영구 실패의 정의**: `approve`가 POINT Leg의 예약을 잠갔는데 HELD가 아니거나, 금액·회원이 결제와 다르거나, 배분 행 합계가 예약 금액과 다른 경우다. 이 검사는 아무것도 바꾸기 전에 한다. ① 설계에서는 예약이 TTL로 풀리지 않으므로 정상 흐름에서는 생기지 않는다. 데이터 불일치(운영자 수기 수정, 버그)에 대비한 방어 경로이며, 인수 테스트는 DB에서 예약 상태를 직접 바꿔 이 상황을 만든다.

**처리 (같은 반영 트랜잭션)**:
1. 카드 승인 사실은 그대로 기록한다. 카드 Attempt SUCCEEDED, `payment_entry` AUTHORIZE, CARD Leg APPROVED.
2. POINT Leg FAILED(새 근거 `POINT_CONFIRMATION_FAILED`). 예약이 HELD였다면(금액 불일치 등) RELEASED로 되돌린다.
3. Payment → `RECOVERING`(비최종, 응답 202).
4. CARD Leg에 보상 취소 Attempt(operation CANCEL, 새 `cancelRequestId`)를 SENDING으로 만들고 Leg 활성 시도로 지정한다. CARD Leg는 CANCELING이 된다.
5. 복구 작업 `SEND_COMPENSATION_CANCEL`을 즉시 실행으로 예약한다.
6. 운영 로그 WARN 1회(paymentId, legId, 사유 코드만).

**보상 전송**: 작업자가 `SEND_COMPENSATION_CANCEL`을 선점하면 그 Attempt의 `cancelRequestId`로 카드 취소를 **보낸다**. 결과는 2b의 취소 결과 반영과 같은 규칙을 따르되, 도착 상태가 다르다.

| 보상 취소 결과 | 반영 |
|---|---|
| CANCELED(금액 일치) | 카드 CANCEL 원장, CARD Leg CANCELED, Payment FAILED(근거 `COMPENSATED`) |
| Unknown·금액 불일치 | 작업 유형을 `INQUIRE_CANCELLATION`으로 바꿔 2b 조회 경로에 넘긴다. Payment는 RECOVERING 유지 |
| REJECTED | 보상 Attempt REJECTED, CARD Leg APPROVED로 복귀(2b `restoreApproved`와 같은 근거), Payment RECOVERING 유지, 작업 PARKED, WARN. 운영자가 결제사와 대조한다(자동 재전송 없음) |
| 확정 미처리(조회 경로의 `NOT_FOUND_FINAL`) | 같은 `cancelRequestId`로 한 번 더 보낼 수 없으므로(Mock 410), 새 보상 Attempt를 만들고 `SEND_COMPENSATION_CANCEL`을 다시 예약한다 |

**보상 작업의 운영자 재시도**: 2b의 운영자 재시도(`retryNow`)는 "조회만 예약하고 다시 보내지 않는다"가 원칙이다. 그런데 지금 코드는 작업 유형을 가리지 않고 PARKED를 PENDING으로 되돌린다. 그래서 `SEND_COMPENSATION_CANCEL` 작업의 재시도는 409(`OPS_RETRY_NOT_ALLOWED`, 새 운영 오류 코드)로 거부한다. 거절된 보상 건은 결제가 RECOVERING에 남아 주문의 새 결제도 막힌다. 이것이 Phase 3의 의도된 끝 상태이며, 새 보상 시도를 만드는 운영 조치는 9절 이월이다(설계자 판단, 빌더 점검 반영).

`INQUIRE_CANCELLATION` 반영기는 Payment가 CANCELING이면 지금처럼 동작하고, RECOVERING이면 위 표의 도착 상태(FAILED, RECOVERING 유지)를 쓴다.

**"복구는 조회만" 원칙과의 관계**: 2a~2c는 "복구 작업은 새 승인·취소를 보내지 않는다"를 원칙으로 삼았다. 보상 취소는 그 첫 예외다. 근거는 다음과 같다.
- 보내기 전에 SENDING Attempt와 작업이 커밋된다(2a의 "보내기 전에 기록"은 지킨다).
- 같은 Attempt의 재전송은 같은 `cancelRequestId`라 결제사에서 멱등이다.
- 보상은 이미 승인된 돈을 돌려주는 방향이라, 승인 재전송처럼 이중 승인을 만들 수 없다.

승인 재전송 금지는 그대로 유지한다. `SEND_COMPENSATION_CANCEL`은 operation이 CANCEL이고 Payment가 RECOVERING인 Attempt에만 쓸 수 있으며, 어긋나면 2b의 `TASK_OPERATION_MISMATCH`처럼 반영 실패로 센다.

### 5.8 API와 응답 코드

| 상황 | 코드 |
|---|---|
| 복합·포인트 단독 결제, 최종 결과 | 201 (기존 규칙) |
| 결제·재요청 결과가 RECOVERING | 202 (비최종) |
| 포인트 부족(계정 없음, 사용 가능 부족, 유효 Lot 부족) | 422 `INSUFFICIENT_POINTS`. 결제·멱등 행 없음, 같은 키 재시도 가능 |
| 허용하지 않는 Leg 조합 | 400 `UNSUPPORTED_PAYMENT_METHOD` |
| 카드 Leg가 있는데 `authToken` 없음 | 400 `INVALID_REQUEST` |
| RECOVERING 결제의 취소 | 409 `PAYMENT_NOT_CANCELABLE` |
| 포인트 단독 결제 취소 | 200 CANCELED |

**운영 API** (`X-Ops-Token`, `X-Operator-Id`, 2b와 같은 인증·감사 로그):
- `POST /v1/ops/points/earn` 본문 `{memberId, amount, expiresAt, earnRef}`. 계정이 없으면 만든다. Lot 1개, `point_ledger` EARN, 계정 `balance`를 늘린다. `earnRef`(1~64자)가 이미 있으면 `point_lot.earn_ref`로 기존 Lot을 찾아 `memberId`·`amount`·`expiresAt`(마이크로초 절삭 후)을 비교한다. 같으면 200과 기존 결과, 다르면 409다. `earn_ref`는 PDF 표에 없는 컬럼이며 재생 비교와 결과 반환을 위해 더했다(설계자 판단, 빌더 점검 반영). `expiresAt`이 지금 이전이면 400이다.
- `GET /v1/ops/points/{memberId}`는 `{balance, reserved, available, lots[]}`를 돌려준다.

조회 응답(`GET /v1/payments/{id}`)의 Leg 목록에는 POINT Leg가 함께 나온다. 기존 형식 그대로이며 필드 추가는 없다.

### 5.9 상태 기계 변경

- Payment: `PROCESSING|UNKNOWN → RECOVERING`(보상 시작), `RECOVERING → FAILED`(보상 취소 확정). RECOVERING은 비최종이고 취소할 수 없다. 주문의 활성 결제로 남아 새 결제는 409다.
- Leg(POINT): `PROCESSING → APPROVED | FAILED`, `APPROVED → CANCELED`. POINT Leg는 Attempt가 없어 UNKNOWN·CANCELING을 거치지 않는다.
- Leg(CARD): 보상 시 `APPROVED → CANCELING → CANCELED`(2b와 같은 전이).
- `FailureEvidence`에 `POINT_CONFIRMATION_FAILED`(POINT Leg)와 `COMPENSATED`(Payment)를 추가한다.
- 예약: `HELD → CONFIRMED | RELEASED`, `CONFIRMED → RESTORED`. 그 밖의 전이는 도메인이 거부한다. PDF "같은 예약 ID로 중복 실행해도 변화 없음"은 같은 목표 상태로의 재요청을 무시하는 것으로 구현한다.

### 5.10 선행: M-6 FK

`idempotency_request.payment_id`, `orders.active_payment_id`에 FK를 둘지 정한다. 둘 다 TX1에서 같은 트랜잭션이 막 만든 결제 행을 가리킨다. 그래서 FK 검사가 잡는 부모 행 공유 잠금은 다른 트랜잭션과 경합하지 않을 것으로 본다. V6 첫 부분에 두 FK를 추가하고, 기존 T01·T02 동시성 인수 테스트와 전체 테스트가 통과하면 확정한다. 교착이나 지연 회귀가 보이면 FK를 빼고, 근거를 `decisions.md`에 남겨 이월을 닫는다. 이 작업은 계획의 첫 Task다.

## 6. 검증 시나리오

| ID | Given / When | Then |
|---|---|---|
| T06 | 회원 잔액 10,000P, 서로 다른 주문의 8,000P 포인트 단독 결제 2건 동시 | 1건 201 PAID, 1건 422. USE 원장 1건, 사용 가능 2,000 ≥ 0, I-04 등식 성립 |
| T06' | 같은 조건을 복합결제(카드 Mock 지연)로 | 1건만 예약 성공, 다른 건은 카드 호출 전에 422. 카드 승인 1회 |
| T07 | 포인트 예약 후 카드 DECLINED | 예약 RELEASED, USE 원장 없음, FAILED, 사용 가능 잔액 원복 |
| T07' | 카드 응답 유실 → 조회 `NOT_FOUND_FINAL` | 조회 확정까지 예약 HELD 유지, 확정 후 RELEASED, FAILED |
| T08b | 복합결제 PAID 후 카드 취소 응답 유실 | CANCELING → 조회 후 CANCELED, RESTORE 원장 정확히 1건, 잔액 원복 |
| P-1 | PDF p.11 표: 적립 30,000 → 카드 80,000 + 포인트 20,000 | 단계별 (총 잔액, 예약, 사용 가능) = (30,000, 0, 30,000) → (30,000, 20,000, 10,000) → (10,000, 0, 10,000) → 취소 후 (30,000, 0, 30,000) |
| P-2 | 카드 응답 유실 → 조회 APPROVED | 조회 확정 전까지 HELD, 확정 트랜잭션에서 USE·PAID |
| P-3 | 만료일이 다른 Lot 3개에서 예약 | 만료일 가까운 Lot부터 배분, 만료된 Lot 제외 |
| P-4 | 복원 대상 Lot이 이미 만료 | RESTORE + EXPIRE가 같은 트랜잭션, 잔액에 만료분 미포함 |
| P-5 | 포인트 단독 결제·취소, 같은 키 재요청 | 201 → 200 재생, 취소 200, 원장 USE 1·RESTORE 1 |
| P-6 | 카드 승인 직전 예약을 "정합하게 수기 해제"함: 테스트가 SQL로 예약 RELEASED와 함께 계정·Lot의 `reserved`도 되돌림 | RECOVERING(202) → 보상 취소 전송 → FAILED(`COMPENSATED`). 카드 AUTHORIZE·CANCEL 원장 각 1건, USE 없음 |
| P-6' | P-6에서 보상 취소가 REJECTED | RECOVERING 유지, 작업 PARKED, 운영자 재시도 409, 같은 주문 새 결제 409 |
| P-7 | P-6에서 보상 취소 응답 유실 | `INQUIRE_CANCELLATION`으로 넘어가 조회 후 FAILED. 보상 Attempt 전송 1회 |
| P-8 | 적립 API 같은 `earnRef` 재전송·내용 변경 | 200 재생 / 409, EARN 원장 1건 |
| P-9 | 결제 반영 중 포인트 확정 트랜잭션 강제 롤백 | 작업 재시도로 PAID, USE 1건(일시 오류는 보상 경로로 가지 않음) |

모든 포인트 인수 테스트는 끝에 I-04 검사 도우미(5.1의 네 등식)를 호출한다. P-6이 합계 컬럼까지 함께 고치는 이유는, 보상 경로는 데이터 불일치를 바로잡는 곳이 아니기 때문이다. 보상 경로는 카드 돈을 돌려주는 일만 하고, 포인트 합계가 이미 어긋나 있었다면 그대로 둔다. 그 불일치는 I-04 검사와 Phase 4 대사가 드러낸다(설계자 판단, 빌더 점검 반영).

## 7. 빌더에게 맡기는 것

- 엔티티·리포지토리 구성과 클래스 이름(`PointReservationService` 등). 단 5.1~5.9의 동작과 패키지 의존 규칙은 지킨다.
- `Payment.markPaid`·`markCanceled`의 다중 Leg 시그니처 형태.
- 예약 `expires_at` 기본값을 설정값으로 둘지 상수로 둘지.
- 운영 잔액 조회 응답의 Lot 목록 정렬과 필드 이름.
- 테스트에서 영구 실패를 만드는 방법(직접 SQL 또는 테스트 전용 훅). 운영 코드에 장애 주입 경로를 넣지 않는다.
- 태스크 분할 순서. 다만 5.10(M-6 FK)이 첫 Task다.

## 8. 결정 기록에 추가할 것

- `decisions.md` "HTTP 응답 코드" 표: `CANCEL_NOT_SUPPORTED` 행을 지우고 `INSUFFICIENT_POINTS` 422, RECOVERING 202, RECOVERING 취소 409를 추가한다.
- "Phase 3 포인트 결정" 절: 4절 접근 방식, 5.1 원장 참조 표와 `POINT` 예약어, 5.4 예약 TTL 미사용, 5.6 복원·즉시 만료, 5.7 보상 정의와 "복구는 조회만"의 첫 예외, 5.10 M-6 결과.

## 9. 이월

- 만료 배치(EXPIRE 일괄)와 만료 임박 예약 우선 조회(PDF p.11).
- 예약 TTL 해제 작업. 결제와 연결되지 않은 예약이 생길 수 있는 구조가 되면 다시 본다.
- 부분 취소와 환불 배분 순서(PDF p.12 미구현 목록).
- 보상 취소 REJECTED 건의 운영 조치 API(새 보상 Attempt 생성). 지금은 PARKED + 운영자 대조이고 재시도는 409다.
- 포인트 잔액·예약 적체 지표 → Phase 5.
