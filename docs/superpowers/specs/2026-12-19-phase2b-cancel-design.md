# Phase 2b 설계 — 카드 전액 취소와 복구 작업 격리

2026-12-19 · 기준 문서: 올리브영 통합결제플랫폼 아키텍처 제안서(PDF p.3, p.4, p.6, p.7, p.9), [설계 결정](../../spec/decisions.md), [Phase 2a 설계](2026-12-18-phase2a-recovery-design.md), Phase 2a 결과(`main` `22dc66b`)

## 1. 의도

Phase 2a는 결과를 모르는 **승인**을 정확히 회복했다. Phase 2b는 같은 원칙을 **취소**로 넓힌다. 결제사가 취소했는지 알 수 없는 결제는 CANCELING으로 두고, 작업자가 결제사에 조회해 CANCELED 또는 PAID로 확정한다(T08a). 확정할 수 없으면 CANCELING을 유지한다. 결제사 계약으로 "처리되지 않았음"이 증명될 때만 취소 미처리로 닫는다.

또 2a가 남긴 운영 공백을 메운다. 2a 작업자는 **앱이 결과를 반영하지 못하는 작업**(반영 트랜잭션이 계속 롤백되거나 불변식 위반으로 결과가 버려지는 작업)을 재예약하지 않았다. 그래서 이런 작업은 lease가 끝날 때마다 다시 조회됐고, 운영자가 손쓸 방법도 없었다. 2b는 이런 작업을 재예약하고, 연속 실패하면 **격리(PARKED)**해 자동 처리에서 뺀다. 운영 API로 격리된 작업을 보고 다시 시도할 수 있게 한다.

이 프로젝트는 포트폴리오다. PDF p.19의 "외부 승인과 내부 원장의 정합성, 미확정 거래 관리"를 취소까지 코드와 장애 테스트로 증명하는 것이 목적이다.

| 단계 | 내용 | 검증 |
|---|---|---|
| 2a 복구 (완료) | 결제사 조회, 복구 작업 테이블과 작업자, 확정 미처리 계약 | T03, T04 |
| **2b 취소 (이 문서)** | 카드 전액 취소, CANCELING 복구, 반영 실패 재예약·격리, 운영 API | T08a |
| 2c 라우팅·CB | Mock B, 라우팅 정책, 결제사별 Circuit Breaker | T05 |

## 2. 목표 · 비목표 · 반목표

**목표**
- 카드 단독 결제를 전액 취소한다. 성공하면 CANCELED, 취소 원장 1건, 응답 200이다.
- **T08a 취소 응답 유실**: Mock이 취소를 저장한 뒤 응답이 timeout을 넘긴다. 결제는 CANCELING으로 남고 응답은 202다. 작업자가 취소 요청 ID로 조회해 CANCELED로 확정한다. 취소 호출 1회, 취소 원장 1건이다.
- 결제사가 취소를 명시적으로 거절하면 결제는 PAID로 돌아간다(PDF p.7). 취소 요청이 결제사에 도착하지 않았음이 확정되면(유효 기한이 지난 뒤의 `NOT_FOUND_FINAL`) 이것도 PAID로 돌아간다. 두 경우 모두 다시 취소할 수 있다.
- 작업자가 반영하지 못한 작업은 lease 만료를 기다리지 않고 백오프로 재예약한다. 같은 작업에서 반영 실패가 연속 N회(기본 3) 나면 PARKED로 격리한다.
- 결제사 미확정(조회 실패, NOT_FOUND, PENDING, 금액 불일치, LEGACY 미처리)은 격리하지 않는다. 2a처럼 5분 상한 백오프와 30분 알림으로 계속 조회한다.
- 운영 API로 복구 작업을 상태·유형·사유·일자로 조회하고, PENDING·PARKED 작업을 "지금 조회"로 다시 예약한다. 재예약은 감사 로그에 남긴다.
- 2a의 승인 복구 동작과 테스트(311개)는 바뀌지 않는다.

**비목표 (이후 단계)**
- 부분 취소(PDF p.2 MVP 범위 밖).
- 복합결제 취소와 포인트 복원(T08b) → Phase 3. 2b는 CARD Leg 하나뿐인 결제만 취소한다.
- 잘못 확정된 건의 정정(예: 결제사 기록 유실로 FAILED가 된 실제 승인). 불변식 I-05·I-06과 맞물린 별도 설계 주제라서 이월한다(9절).
- `idempotency_request.payment_id`, `orders.active_payment_id`의 FK(M-6). 다시 이월한다(9절).
- 선점 실패 행의 식별·격리(2a L-1). 선점 트랜잭션은 롤백되면 어느 행이 원인인지 남지 않는다. 연속 실패·적체 감시와 함께 Phase 5 후보로 둔다.
- Spring Security와 운영자 계정 관리. 운영 API는 고정 토큰으로만 보호한다(5.7).
- Mock B, 라우팅, Circuit Breaker → 2c.

**반목표 (기술적으로 동작해도 실패로 본다)**
- 조회 실패, NOT_FOUND, PENDING, 4xx/5xx, timeout을 "취소 실패"로 보고 PAID로 되돌리는 것. 그러면 결제사에서는 취소됐는데 앱은 PAID로 남아 다시 취소하거나 정산에 넣을 수 있다.
- 복구 중 **취소를 다시 보내는 것**. 작업자는 조회만 한다(PDF p.9 "자동 재승인은 하지 않는다"를 취소에도 적용).
- 한 결제에 진행 중인 취소 시도가 둘 이상 생기는 것.
- 같은 외부 취소로 취소 원장이 두 번 생기거나, Leg의 누적 취소액이 승인액을 넘는 것(I-03).
- 결제사 미확정 작업을 PARKED로 옮겨 조회를 멈추는 것. 격리는 앱 쪽 반영 실패에만 쓴다.
- 운영 API가 승인이나 취소를 직접 실행하거나, 작업 결과를 운영자 입력으로 확정하는 것(PDF p.6 "승인/입금 재실행을 직접 강제하지 않는다").
- 운영 API 응답이나 로그에 authToken, 외부 거래 ID, 예외 메시지, 결제사 응답 값이 나가는 것.

## 3. 제약 (Phase 1·2a에서 이어짐)

- 결제사 호출은 트랜잭션 밖이다. 락 순서는 Payment → Leg → Attempt → recovery_task다.
- 확정 근거는 검증을 통과한 결제사 응답의 명시적 결과와, `WINDOWED` 계약의 `NOT_FOUND_FINAL`뿐이다. 그 외는 모두 미확정이다.
- 결제사 응답은 Phase 1·2a와 같은 엄격 검증(HTTP 200, Content-Type, 중복 키·타입, 요청 ID 일치, 상태별 필수 필드, 크기 상한)을 거친다. 검증 실패는 Unknown(요청)이나 Failed(조회)다.
- authToken, 예외 메시지, 요청 본문, 결제사 응답 값은 로그와 오류 응답에 남기지 않는다. SQL 실패 로그는 `SqlFailureSummary`의 허용 목록 규칙을 따른다. 새 제약은 허용 목록에 넣는다.
- 스키마는 Flyway V4부터 추가한다. V1~V3는 수정하지 않는다. Mock은 자기 마이그레이션 V2부터다.
- 시각은 주입된 `Clock`에서 트랜잭션마다 한 번 읽는다. 결제사에 보내는 요청 시각은 마이크로초로 절삭한 Attempt `created_at`이다(2a 5.1).
- 원장 `source_ref` 유일 제약이 중복 반영의 최종 방어다.
- 작업자의 한 건씩 선점, `Propagation.NEVER`, 실행 내 중복 선점 제외, 늦은 결과의 version·lease_owner 검사는 그대로다.

## 4. 접근 방식

### 4.1 취소 조회를 작업자에 올리는 방식

| 안 | 내용 | 결정 |
|---|---|---|
| **A. 작업자 하나, 유형별 처리기** | 선점·lease·백오프·알림·격리는 `RecoveryWorker`가 공유하고, `task_type`별 처리기가 "조회 → 해석 → 반영"을 맡는다 | **채택.** 2a 리뷰에서 다듬은 동시성 보장(한 건씩 선점, version·lease 검사, 실행 내 제외)을 한 곳에서만 유지한다. 격리와 운영 API도 유형과 무관하게 동작한다. Phase 3 보상 작업도 처리기 하나로 더할 수 있다 |
| B. 취소 전용 작업자 | 선점·lease 로직을 복제한 별도 작업자 | 기각. 2a M-1 같은 동시성 결함을 두 곳에서 지켜야 하고, 격리·운영 API가 두 갈래가 된다 |
| C. 원 승인 조회로 통합 | 원 승인 requestId 조회가 `CANCELED`까지 돌려준다 | 기각. 취소 Attempt가 자기 요청 ID로 확정되지 않는다. 같은 결제에 취소를 두 번 시도하면 어느 시도가 처리됐는지 구분할 수 없다. PDF p.7 "취소 역시 별도 Attempt를 기록한다"와 어긋난다 |

A의 위험은 2a 작업자를 리팩터링해야 한다는 점이다. 그래서 **동작을 바꾸지 않는 리팩터링을 먼저 독립 Task로 커밋**하고(기존 테스트 전부 통과가 완료 조건), 그 위에 취소를 올린다.

### 4.2 2a 이월 항목의 범위

| 안 | 내용 | 결정 |
|---|---|---|
| A. PDF 범위만 | 취소, CANCELING 복구, 운영 API 조회·retry | 기각. 2a가 "2b에서 다룬다"고 기록한 재예약·격리가 다시 밀린다. 운영 API의 retry도 쓸 대상이 거의 없다 |
| **B. 재예약·격리 포함** | A에 반영 실패 재예약과 PARKED 격리, 운영 API의 격리 조회·해제를 더한다 | **채택(사용자 결정).** 2a M-1 한계(실행 사이 공정성 없음, lease 주기 재조회)를 해소하고 운영 API에 실제 쓸모가 생긴다 |
| C. 정정·FK까지 | B에 잘못 확정된 건의 정정과 FK 추가 | 기각. 정정은 확정 원장 불변(I-06)과 맞물린 별도 설계 주제라 2b 범위가 크게 늘어난다 |

## 5. 설계

### 5.1 결제사 취소 계약 (Mock A)

PDF p.6의 `cancel(cancelRequestId, originalExtTxId, amount)`에 2a처럼 `requestedAt`을 더한다.

**취소 요청** `POST /v1/cancellations`

본문: `cancelRequestId`, `originalExtTxId`, `amount`(원 단위 양의 정수), `requestedAt`(ISO-8601 UTC). 앱은 취소 Attempt의 `merchant_request_id`와 `created_at`을 보낸다.

**판정은 cancelRequestId 행 하나로 고정하고, 원거래 단위로 직렬화한다.** 2a의 승인 판정(2a 5.1)과 같이 새 테이블 `mock_cancellation`의 기본키는 `cancel_request_id`다. 상태는 `CANCELED`, `REJECTED`, `NOT_PROCESSED`, `CONFLICTED`, `PENDING`(테스트 주입 전용) 중 하나다. 행에는 요청의 `original_ext_tx_id`와 `amount`를 저장한다.

**원거래 잠금(리뷰 H-1).** 요청 ID별 기본키만으로는 **서로 다른** 두 cancelRequestId 행의 경합을 막지 못한다. 예를 들어 X의 `CANCELED` 삽입과 Y의 tombstone 삽입은 서로 다른 행이라 동시에 성공할 수 있다. 그래서 새 판정을 쓰는 모든 경로(취소 POST, 취소 조회의 tombstone)는 먼저 `mock_authorization`의 원거래 행을 `SELECT ... FOR UPDATE`로 잠근다. 같은 원거래에 대한 취소 판정은 이 잠금으로 한 줄로 선다. 원거래 행이 없으면 잠글 것이 없다. 하지만 그 원거래에 성공한 취소도 있을 수 없으므로(아래 표에서 `REJECTED`) 경합이 문제 되지 않는다. 원거래 조회를 위해 `mock_authorization.ext_tx_id`에 유일 인덱스를 추가한다(Mock V2).

**취소 요청** 판정 (원거래 잠금 뒤 순서대로)

| 조건 | 기록 | 응답 |
|---|---|---|
| 같은 cancelRequestId 행이 있고 `originalExtTxId`·`amount`가 같다 | 그대로 | 저장된 판정을 다시 돌려준다(멱등). `PENDING` 행이면 202(앱은 Unknown) |
| 같은 cancelRequestId 행이 있고 내용이 다르다 | 그대로 | 409 |
| 원거래가 다른 cancelRequestId로 이미 `CANCELED`다 | `CONFLICTED` | 409 `ALREADY_CANCELED` |
| `now - requestedAt > window` | `NOT_PROCESSED` | 승인과 같은 기한 밖 거절(앱은 200이 아니면 Unknown) |
| 원거래가 없거나 `APPROVED`가 아니다 | `REJECTED`(`ORIGINAL_NOT_APPROVED`) | 200 `REJECTED`(`rejectCode`, `amount`) |
| `amount`가 원거래 금액과 다르다(전액 취소만 지원) | `REJECTED`(`AMOUNT_NOT_FULL`) | 200 `REJECTED`(`rejectCode`, `amount`) |
| 그 외 | `CANCELED` + 새 `cancelExtTxId` | 200 `CANCELED`(`cancelExtTxId`, `amount`) |

- **충돌 검사가 기한 검사보다 먼저다(리뷰 H-1).** 이미 취소된 원거래에 기한이 지난 새 요청이 늦게 도착해도 `NOT_PROCESSED`가 아니라 `CONFLICTED`로 기록한다. `NOT_PROCESSED`가 저장되면 이후 조회가 `NOT_FOUND_FINAL`이 되고, 앱은 이미 취소된 결제를 PAID로 되돌린다.
- **원거래당 성공한 취소는 하나**: 원거래 잠금이 1차 방어다. 2차 방어로 `CANCELED`일 때만 값이 채워지는 생성 컬럼(`canceled_original_ext_tx_id`)에 유일 제약을 건다.
- **`ALREADY_CANCELED`를 거절로 쓰지 않는 이유**: 앱은 이전 취소 시도가 REJECTED나 NOT_SENT로 확정된 뒤에만 새 취소 시도를 만든다(5.3). 그러니 이 응답은 앱과 결제사의 기록이 어긋났거나, 앱 밖의 경로로 원거래가 취소됐다는 뜻이다. 이걸 "취소 거절"로 읽으면 결제사에서는 취소된 결제를 PAID로 되돌린다. 그래서 409로 두고 앱은 Unknown으로 처리한다.
- **`CONFLICTED` 행을 남기는 이유(빌더 점검에서 발견)**: 409 때 아무것도 쓰지 않으면, 기한이 지난 뒤 그 cancelRequestId 조회가 tombstone을 만들고 `NOT_FOUND_FINAL`을 돌려준다. 그래서 409 판정도 행으로 고정한다. 같은 cancelRequestId 재요청은 다시 409, 조회는 `CONFLICT`다.
- **요청 거절에도 금액을 넣는다(리뷰 M-4).** 요청 응답과 조회 응답의 `REJECTED`가 같은 필드(`rejectCode`, 저장된 요청 `amount`)를 갖는다. 앱은 두 경로 모두 같은 규칙으로 확정한다. 금액이 있고 취소 Attempt 금액과 같을 때만 거절로 확정한다. 금액이 없거나 타입이 틀리면 응답 검증 실패(요청: Unknown, 조회: Failed)다. 금액이 다르면 금액 불일치(미확정)다.
- **원 승인 기록은 바꾸지 않는다.** 원 승인 조회(`GET /v1/authorizations/{id}`)는 취소된 뒤에도 `APPROVED`를 돌려준다. 취소 여부는 취소 조회로만 확인한다(4.1 C 기각).
- 기한 밖 거절의 HTTP 상태와 본문은 승인과 같게 둔다. 거절 코드는 Mock 계약 값이고, 앱은 로그와 응답에 넣지 않는다.

**취소 조회** `GET /v1/cancellations/{cancelRequestId}?requestedAt=&originalExtTxId=`

PDF p.6의 `inquire(requestId)`에 2a처럼 `requestedAt`을 더하고, 2b에서 `originalExtTxId`를 더한다(리뷰 H-1). 기록이 없는 요청 ID를 조회할 때, 기한 만료로 확정하기 전에 원거래가 이미 취소됐는지 확인하기 위해서다.

판정 순서:
1. cancelRequestId 행이 있으면 저장된 `original_ext_tx_id`가 쿼리 값과 같은지 확인한다. 다르면 400이다(앱은 Failed). 같으면 저장된 판정으로 응답한다. 잠금은 잡지 않는다.
2. 행이 없고 기한 안이면 아무것도 쓰지 않고 `NOT_FOUND`다.
3. 행이 없고 기한이 지났으면 원거래 행을 잠근 뒤 cancelRequestId 행을 다시 읽는다(그사이 들어온 요청이 있을 수 있다). 여전히 없으면 다음과 같이 쓴다.
   - 원거래가 다른 cancelRequestId로 `CANCELED`면 `CONFLICTED`를 넣고 `CONFLICT`를 돌려준다.
   - 그 외에는 `NOT_PROCESSED`를 넣고 `NOT_FOUND_FINAL`을 돌려준다(tombstone).

| 결과 | 의미 | 앱의 처리 |
|---|---|---|
| `CANCELED` + `cancelExtTxId` + `amount` | 취소됨 | 금액이 취소 Attempt와 같으면 확정: CANCELED |
| `REJECTED` + `rejectCode` + `amount` | 거절됨 | 금액이 같으면 확정: PAID로 복귀 |
| `NOT_FOUND` | 기록 없음, 아직 기한 안 | 미확정 유지 |
| `NOT_FOUND_FINAL` | 기록 없음, 기한 지남, 원거래에 다른 성공 취소 없음 → 이후 도착해도 취소하지 않음 | `WINDOWED`면 확정: NOT_SENT, PAID로 복귀 |
| `PENDING` | 받았지만 처리 중 | 미확정 유지 |
| `CONFLICT` | 원거래가 이미 다른 취소로 취소돼 이 요청은 처리되지 않았다(`CONFLICTED` 행) | 확정하지 않는다. CANCELING 유지, `last_outcome = CANCEL_CONFLICT`, 이 상태에 들어올 때 WARN 1회(2a `AMOUNT_MISMATCH` 규칙). 앱과 결제사 기록이 어긋났다는 뜻이라 운영자 대조가 필요하다. 결제사 응답이 있는 경우라 앱 반영 실패가 아니므로 격리하지 않고 계속 조회한다 |

- tombstone이나 `CONFLICTED` 삽입이 기본키에 걸리면 행을 다시 읽어 그 판정으로 응답한다. 원거래 잠금 아래에서는 생기지 않지만, 원거래 행이 없는 경우를 위한 방어다.
- 상태를 바꾸는 GET이므로 2a와 같이 HEAD는 405, 응답에는 `Cache-Control: no-store`를 붙인다. `requestedAt` 형식 규칙도 같다. `originalExtTxId`가 없거나 비어 있으면 400이다.
- 기한(`authorization-window`)은 승인과 같은 설정값을 쓴다. 별도 값이 필요하다는 근거가 없기 때문이다.
- `PENDING`은 계약상 존재하며 Mock에서는 테스트 주입으로만 만든다(아래).

**장애 주입 (테스트 프로필 전용).** 취소 요청에는 authToken이 없어서 Phase 1의 `mock-delay-N` 토큰 방식을 쓸 수 없다. 정상 흐름에서는 앱이 항상 승인된 원거래를 전액으로 취소하므로 `REJECTED`도 저절로 나오지 않는다. 그래서 2a의 시각 지정 API 옆에 **원거래 ID 단위 취소 동작 예약** admin API를 둔다. (설계자 결정. 앱이 만드는 cancelRequestId는 테스트가 미리 알 수 없지만, 원거래 extTxId는 승인 직후 알 수 있다.)

| 예약 동작 | 효과 | 쓰는 테스트 |
|---|---|---|
| `DELAY_AFTER_SAVE(ms)` | 정상 판정을 저장한 뒤 응답을 지연 | T08a |
| `REJECT` | 정상 판정 대신 `REJECTED`(`TEST_REJECT`, 요청 금액) 저장 | 취소 거절 |
| `HOLD` | 정상 판정 대신 `PENDING` 행 저장, 202 응답 | 미확정 유지, 동시 취소(M-1) |
| `DROP_BEFORE_SAVE` | 아무것도 쓰지 않고 연결을 끊음 | 확정 미처리 보조 |

- 예약은 원거래 ID에 걸리고 그 원거래의 **다음 취소 요청 한 건**이 소비한다. 운영 프로필에서는 이 API를 끈다. 초기화 API가 예약과 `mock_cancellation`을 모두 지운다.
- **`HOLD`와 조회의 연결(리뷰 L-2).** 예약은 원거래 기준이지만 소비 시점에 cancelRequestId 행(`PENDING`)으로 바뀐다. 그래서 이후 조회는 요청 ID로 `PENDING`을 찾는다. 이 행은 해제 전까지 유지되고 시간이 지나도 저절로 바뀌지 않는다. 기한 경계에서도 행이 있으므로 tombstone이 생기지 않는다. 기한 안에 받은 요청이기 때문이다. 해제 admin API(`release`, 요청 ID 지정)는 원거래를 잠그고, 기한 검사를 빼고 정상 판정 표를 적용해 행을 `CANCELED`·`REJECTED`·`CONFLICTED` 중 하나로 바꾼다.
- 정확한 경로·형식은 빌더가 정한다(7절).

**포트.** `PaymentGateway`에 두 메서드를 더한다.
- `CancelResult cancel(CancellationRequest request)`: `Canceled(cancelExtTxId, amount)`, `Rejected(rejectCode, amount)`, `Unknown(reason)`.
- `CancellationInquiryResult inquireCancellation(CancellationInquiryRequest request)`: `Canceled(cancelExtTxId, amount)`, `Rejected(rejectCode, amount)`, `NotFound`, `NotFoundFinal`, `Pending`, `Conflict`, `Failed(reason)`.
- 두 요청 타입 모두 provider, merchantRequestId(취소 요청 ID), requestedAt, originalExtTxId를 가진다. `CancellationRequest`는 amount도 가진다.
- `originalExtTxId`의 출처: 취소 Attempt가 속한 Leg의 AUTHORIZE 원장(`payment_entry.action = AUTHORIZE`)이 가리키는 승인 Attempt의 `ext_tx_id`다. 취소 TX1은 이 값을 읽어 호출에 쓴다. 작업자는 선점 트랜잭션에서 같은 경로로 읽어 `ClaimedTask`에 담는다. 승인 Attempt는 SUCCEEDED로 확정된 뒤 바뀌지 않으므로 잠그지 않고 읽는다. 반영 단계에서도 다시 읽어 선점 때 값과 비교한다(`REQUEST_MISMATCH`).
- 어댑터는 상태별 필수 필드를 검증한다. `CANCELED`는 `cancelExtTxId`(비어 있지 않음)와 `amount`, `REJECTED`는 `amount`가 필수다. `amount`는 양의 JSON 정수여야 한다. 누락·타입 오류는 Unknown(요청)이나 Failed(조회)다.

### 5.2 상태 기계 변경

**Payment**: `CANCELING`, `CANCELED`를 추가한다. 최종 상태는 PAID, FAILED, CANCELED다.

| 전이 | 근거 |
|---|---|
| PAID → CANCELING | 취소 TX1 |
| CANCELING → CANCELED | 취소 TX2 또는 작업자 조회의 `Canceled`(금액 일치) |
| CANCELING → PAID | 취소 TX2 또는 작업자 조회의 `Rejected`(금액 일치), 또는 `NOT_FOUND_FINAL`(`WINDOWED`) |

- CANCELING → PAID 전이는 2a의 FAILED처럼 **근거 인자를 받는다**. 근거는 `GATEWAY_CANCEL_REJECTED`, `CONFIRMED_CANCEL_NOT_PROCESSED` 둘이다. 근거 없는 복귀 경로는 두지 않는다. 근거는 컬럼으로 저장하지 않는다. 취소 Attempt의 상태(REJECTED, NOT_SENT)로 추적할 수 있기 때문이다(2a 5.2와 같은 결정).
- CANCELING은 "취소 중"과 "취소 결과 미확정"을 모두 뜻한다(PDF p.7). 별도의 취소 UNKNOWN 상태를 두지 않는다. 미확정 여부는 취소 Attempt 상태(SENDING/UNKNOWN)로 구분한다.

**Leg**: `CANCELING`, `CANCELED`를 추가한다. Payment와 같이 움직인다: APPROVED → CANCELING → CANCELED 또는 APPROVED.

**Attempt**: 새 상태는 없다. `operation = CANCEL`인 Attempt가 승인과 같은 상태(SENDING, UNKNOWN, SUCCEEDED, REJECTED, NOT_SENT)를 쓴다. `attempt_no`는 Leg의 취소 시도마다 1부터 증가한다(기존 `U(leg_id, operation, attempt_no)`). `gateway_contract`는 항상 `WINDOWED`다.

**Leg의 활성 시도.** `payment_leg.active_attempt_id`는 "그 Leg에서 마지막으로 시작한 외부 호출"을 가리킨다. 취소 TX1은 이 값을 새 취소 Attempt로 바꾼다. 취소가 거절되거나 미처리로 닫혀도 되돌리지 않는다. (설계자 결정)
- 이유: TX2와 작업자의 "활성 시도" 검사를 취소에도 그대로 쓸 수 있다. 승인 Attempt는 PAID가 된 시점에 이미 확정됐으므로 활성 시도에서 빠져도 복구 대상이 아니다.
- 승인 Attempt는 AUTHORIZE 원장의 `attempt_id`로 계속 찾을 수 있다. 취소 요청에 필요한 원거래 ID(`originalExtTxId`)는 이 승인 Attempt의 `ext_tx_id`에서 읽는다.

**원장.** `PaymentEntry`에 `CANCEL` 항목을 더한다. 금액은 취소 Attempt 금액(= 승인 금액), `attempt_id`는 취소 Attempt, `source_ref`는 `CANCEL:<provider>:<cancelExtTxId>`다(접두어 `CANCEL:`로 승인 `source_ref`(`<provider>:<extTxId>`)와 구분한다. 계획 리뷰 M-4에서 확정했고 `docs/spec/decisions.md`의 "취소 원장 `source_ref` 형식"이 근거다).
- **I-03(누적 취소액 ≤ 승인액)**: 도메인 검사(Leg가 CANCELING이고 취소 Attempt 금액 = Leg 금액)와 DB 제약 둘로 지킨다. V4에 `U(leg_id, action)`을 추가한다. MVP는 전액 취소만 지원하고 Leg당 확정 승인도 하나라서, Leg당 AUTHORIZE 1건과 CANCEL 1건을 넘는 원장이 생길 수 없다. 부분 취소나 포인트 원장(Phase 3)에서 이 제약이 맞지 않으면 그때 바꾼다. (설계자 결정)
- CANCELED Payment는 순결제액 0이다(I-03): AUTHORIZE 합 − CANCEL 합 = 0.

**주문.** CANCELED 결제는 주문의 활성 결제로 남는다. 같은 주문의 새 결제는 409다. 취소한 주문을 다시 결제하려면 새 주문을 만든다. (설계자 결정. Phase 1 규칙은 "FAILED일 때만 새 결제 허용"이고, 취소 후 재결제를 허용하면 주문 하나에 확정 원장을 가진 결제가 여럿 생겨 Phase 4 대사가 복잡해진다.)

### 5.3 취소 API

`POST /v1/payments/{id}/cancel`, 헤더 `Idempotency-Key` 필수, 본문 없음(전액 취소만).

**멱등성.** `idempotency_request`의 `operation = CANCEL_PAYMENT`, `client_scope`는 **대상 결제의 channel**이다(취소 요청에는 본문이 없다). `decisions.md`의 "인증이 생기기 전까지 scope는 channel" 결정을 따른다. payload 해시는 paymentId다. 같은 키에 다른 paymentId면 409다. 같은 키 재요청은 새 시도를 만들지 않고 아래 표에 따라 현재 상태로 응답한다.

**권한.** 지금 `GET /v1/payments/{id}`에도 소유자 확인이 없다(Phase 1은 인증 전 단계다). 취소도 같은 수준으로 두고 소유자 확인을 하지 않는다. paymentId만 알면 취소할 수 있다는 한계를 `decisions.md`에 적고, 인증을 도입할 때 조회와 취소를 함께 막는다. (설계자 결정, 빌더 점검에서 발견. 초안의 "GET과 같은 소유자 확인"은 존재하지 않는 기능을 가리켰다.)

**응답.**

| 결제의 현재 상태 | 처리 | 응답 |
|---|---|---|
| PAID (카드 Leg 하나) | 취소를 시작한다(아래 흐름) | 흐름의 결과 |
| PAID (POINT Leg 포함) | 시작하지 않는다 | 409 `CANCEL_NOT_SUPPORTED` (Phase 3) |
| CANCELING | 새 시도를 만들지 않는다 | 202 |
| CANCELED | 새 시도를 만들지 않는다 | 200 |
| PROCESSING, UNKNOWN | 시작하지 않는다 | 409 (PDF "미확정 결제에 대한 취소 409") |
| FAILED | 시작하지 않는다 | 409 |

흐름의 결과:

| 결제사 결과 | 결제 | 응답 |
|---|---|---|
| `Canceled` (금액 일치) | CANCELED | 200 |
| `Rejected` | PAID | 422 `CANCEL_REJECTED` |
| `Unknown`, 금액 불일치 | CANCELING | 202 |

- 같은 키 재요청이 PAID를 보게 되는 경우(이 키의 시도가 거절 또는 미처리로 닫힌 경우)는 422 `CANCEL_REJECTED`로 응답한다. 다시 취소하려면 새 키를 쓴다. (설계자 결정)
- 오류 응답 본문에는 오류 코드만 넣고 결제사 거절 코드는 넣지 않는다.
- `decisions.md`의 응답 코드 표에 위 내용을 추가한다.

**흐름.** 승인과 같은 TX1 → 호출 → TX2 구조다.

1. **TX1 (READ_COMMITTED, 짧은 TX)**: 멱등성 행을 확인·저장하고 Payment → Leg를 잠근다. Payment가 PAID이고 Leg가 APPROVED인지 확인한다. 취소 Attempt(SENDING, `WINDOWED`, 시도 번호 = 이전 취소 시도 + 1, 요청 시각 = 절삭한 now, lease)를 만든다. Leg의 활성 시도를 바꾸고, Payment·Leg를 CANCELING으로 바꾸고, `INQUIRE_CANCELLATION` 작업(PENDING, `next_run_at` = SENDING lease 만료 시각)을 만든다. 커밋한다.
   - **보장 범위(리뷰 M-1)**: 진행 중인(SENDING/UNKNOWN) 취소 Attempt는 결제당 최대 1개다. 서로 다른 키의 취소 두 건은 Payment 잠금으로 직렬화되지만, 두 번째 요청의 응답은 잠금을 얻은 시점의 상태로 정해진다.
     - 첫 요청이 호출 중(CANCELING)이면: 두 번째는 시도를 만들지 않고 202다.
     - 첫 요청이 이미 CANCELED로 확정됐으면: 두 번째는 200이다.
     - 첫 요청이 거절이나 미처리로 PAID로 돌아갔으면: 두 번째는 정상적인 새 취소로 진행한다(새 시도). 첫 시도가 확정적으로 닫힌 뒤이므로 동시 진행이 아니다.
2. **호출 (TX 밖)**: `gateway.cancel(...)`.
3. **TX2 (READ_COMMITTED, 짧은 TX)**: Payment → Leg → Attempt → 작업 순서로 잠근다. Attempt가 SENDING이고 활성 시도인지 확인한다(아니면 무시: 작업자가 먼저 처리했다).

| 결과 | 조건 | 취소 Attempt | Leg | Payment | 원장 | 작업 |
|---|---|---|---|---|---|---|
| Canceled | 금액 일치 | SUCCEEDED + cancelExtTxId | CANCELED | CANCELED | CANCEL 1건 | DONE |
| Canceled | 금액 불일치 | UNKNOWN | CANCELING | CANCELING | 없음 | 첫 조회 간격으로 예약, WARN 1회 |
| Rejected | 금액 일치 | REJECTED | APPROVED | PAID (`GATEWAY_CANCEL_REJECTED`) | 없음 | DONE |
| Rejected | 금액 불일치 | UNKNOWN | CANCELING | CANCELING | 없음 | 첫 조회 간격으로 예약, WARN 1회 |
| Unknown | | UNKNOWN | CANCELING | CANCELING | 없음 | 첫 조회 간격으로 예약(2a `scheduleAfterUnknown`) |

- 요청 응답과 조회 응답의 `Rejected`는 모두 금액을 가지며 같은 규칙으로 대조한다(5.1, 리뷰 M-4). 금액이 없으면 어댑터가 Unknown으로 바꾸므로 위 표의 Unknown 행을 따른다.

**TX2와 작업 상태(리뷰 H-2, 승인·취소 공통).** TX1 뒤 요청 스레드가 지연되는 동안 lease가 만료되고, 작업자 반영이 연속 실패해 작업이 PARKED가 될 수 있다. 이때 활성 Attempt는 아직 SENDING이므로 늦은 TX2는 Attempt 검사를 통과한다. 2a의 TX2 경로(`RecoveryTaskService`)는 작업의 PENDING을 요구하므로, 그대로 두면 TX2 전체가 롤백돼 유효한 결제사 확정 결과를 잃는다. 그래서 기존 소속·활성 시도·상태·응답 검증을 통과한 TX2는 작업 상태에 따라 다음과 같이 처리한다.

| 작업 상태 | TX2 결과 | 처리 | HTTP 응답 |
|---|---|---|---|
| PENDING | 확정 또는 미확정 | 기존 규칙(승인: Phase 1·2a, 취소: 위 표) | 기존 규칙 |
| PARKED | 확정 (금액 일치한 성공·거절) | 도메인 전이와 원장을 기록하고, 같은 트랜잭션에서 작업을 DONE으로 바꾼다. `apply_failure_count = 0`, `parked_at`·`last_failure`는 격리 이력으로 남긴다 | 확정 결과의 응답(승인 201, 취소 200/422) |
| PARKED | Unknown, 금액 불일치 | Attempt를 UNKNOWN으로(`next_check_at` = 첫 조회 간격, CHECK 제약 충족), Payment·Leg는 기존 미확정 전이. 작업은 **PARKED 유지**, `next_run_at`·`retry_count`는 바꾸지 않는다. 자동 재예약하지 않는다 | 202 |
| DONE | 모든 결과 | 정상 경로에서는 Attempt가 이미 확정돼 앞의 Attempt 검사에서 무시된다. 그래도 도달하면 아무것도 바꾸지 않는다 | 현재 상태 |

- PARKED → DONE 전이는 도메인 메서드 하나(`completeFromParked` 성격)로 둔다. 2a의 `complete`가 PENDING을 요구하는 검사는 그대로 유지한다.
- **실패 기록기와의 경합**: TX2와 실패 기록기(5.6)는 모두 작업 행을 잠근다. TX2가 먼저 커밋하면 version이 올라가거나 작업이 DONE이 되므로, 기록기는 version·state 검사에서 아무것도 하지 않는다. 완료된 작업을 다시 격리하지 않고 격리 WARN도 남기지 않는다. 기록기가 먼저 커밋해 PARKED가 되면 TX2는 위 표의 PARKED 행을 따른다.

### 5.4 복구 작업 (`recovery_task`, V4 변경)

**작업 유형.** `INQUIRE_CANCELLATION`을 추가한다. 작업은 취소 Attempt에 붙는다. `U(attempt_id, task_type)`은 그대로 지켜진다.

**상태.** `PENDING`, `DONE`에 `PARKED`를 추가한다.

| 컬럼 (V4 추가) | 의미 |
|---|---|
| `apply_failure_count` | 연속 반영 실패 횟수. 반영 트랜잭션이 커밋되면(확정이든 재예약이든) 0으로 돌린다 |
| `last_failure` | 마지막 반영 실패 사유(아래 표의 코드) |
| `parked_at` | 격리 시각 |

- 선점 쿼리는 그대로 `state = PENDING`만 본다. PARKED는 자동으로 선점되지 않는다.
- `idx(state, next_run_at)`은 운영 API의 상태별 조회에도 쓴다.
- 새 제약 이름은 `SqlFailureSummary` 허용 목록에 넣는다.

**`last_outcome`**은 2a 값 그대로 결제사 미확정 사유로 쓴다(취소 조회도 `NOT_FOUND`, `PENDING`, `INQUIRY_FAILED`, `AMOUNT_MISMATCH`). 취소 조회 전용으로 `CANCEL_CONFLICT`를 더한다. 취소 Attempt는 항상 `WINDOWED`라서 `LEGACY_NOT_FOUND_FINAL`은 나오지 않는다.

### 5.5 작업자

**유형별 처리기.** 작업자는 선점한 작업의 `task_type`으로 처리기를 고른다.

| 책임 | 위치 |
|---|---|
| 선점, lease, 실행 내 중복 제외, 30분 알림, `Propagation.NEVER` | `RecoveryWorker`·`RecoveryClaimer` (공통) |
| 결제사 조회 | 처리기 (승인 조회 / 취소 조회) |
| 반영 TX: 잠금 순서, 늦은 결과 검사, 결과별 전이, 미확정 재예약 | 처리기 (공통 검사는 공유) |
| 반영 실패 기록, 격리 | 공통 (5.6) |

- 선점 결과(`ClaimedTask`)는 유형과 무관한 값(taskId, attemptId, taskType, Attempt의 operation, version, owner, 요청 시각·provider·merchantRequestId, 취소면 originalExtTxId)만 가진다. 조회 요청은 처리기가 만든다.
- **작업 유형과 operation 일치(리뷰 M-2)**: V3의 `U(attempt_id, task_type)`는 같은 Attempt에 다른 유형의 작업이 붙는 것을 막지 않는다. 그래서 잘못된 작업이 엉뚱한 조회를 보내 Mock에 tombstone을 만들 수 있다. `INQUIRE_AUTHORIZATION` ↔ `AUTHORIZE`, `INQUIRE_CANCELLATION` ↔ `CANCEL`만 허용한다. 작업자는 **외부 조회 전에** 선점 결과로 이 조합을 확인한다. 다르면 조회하지 않고 `TASK_OPERATION_MISMATCH` 반영 실패로 기록한다(5.6, 상한에서 PARKED). 반영 단계에서도 잠근 Attempt로 다시 확인한다.
- 알 수 없는 `task_type`은 반영 실패로 기록한다(불변식 위반, 5.6).
- 30분 알림 문구는 유형을 포함한다("승인 결과가 장기 미확정" / "취소 결과가 장기 미확정").

**리팩터링 순서.** 처리기 구조 도입은 동작 변경이 없는 Task로 먼저 커밋한다. 완료 조건은 기존 테스트 전부 통과와 테스트 단언 무변경이다.

**2a 동작이 바뀌는 범위.** "2a 동작 불변"은 리팩터링 Task까지의 약속이다. 5.6의 재예약·격리는 **승인 작업에도 적용하는 의도된 변경**이다. 2a가 "2b에서 다룬다"고 남긴 한계를 고치는 것이기 때문이다. 그래서 2a의 한계를 그대로 단언하던 테스트(예: 반영이 반복 롤백될 때 lease 만료마다 재선점되는 동작, 실행 사이 공정성이 없다는 전제)는 그 Task에서 새 동작에 맞게 고친다. 고친 테스트와 이유는 Task 리뷰 기록에 남긴다. 결제사 미확정 처리, 확정 결과, 원장, 알림에 관한 단언은 바꾸지 않는다.

**취소 조회 반영.** 공통 검사(작업 PENDING, `attempt_id` 일치, 요청 값 일치, version·lease_owner 일치, Attempt SENDING/UNKNOWN, 소속·활성 시도)를 통과한 뒤, Payment·Leg가 CANCELING인지 확인한다. 아니면 버린다.

| 조회 결과 | 조건 | 취소 Attempt | Leg | Payment | 원장 | 작업 |
|---|---|---|---|---|---|---|
| Canceled | 금액 일치 | SUCCEEDED | CANCELED | CANCELED | CANCEL 1건 | DONE |
| Rejected | 금액 일치 | REJECTED | APPROVED | PAID (`GATEWAY_CANCEL_REJECTED`) | 없음 | DONE |
| NotFoundFinal | (`WINDOWED`) | NOT_SENT | APPROVED | PAID (`CONFIRMED_CANCEL_NOT_PROCESSED`) | 없음 | DONE |
| Canceled / Rejected | 금액 불일치 | UNKNOWN | CANCELING | CANCELING | 없음 | 재예약, `AMOUNT_MISMATCH`, WARN(2a 규칙) |
| Conflict | | UNKNOWN | CANCELING | CANCELING | 없음 | 재예약, `CANCEL_CONFLICT`, 진입 시 WARN |
| NotFound / Pending / Failed | | UNKNOWN | CANCELING | CANCELING | 없음 | 재예약, 해당 사유 |

### 5.6 반영 실패 재예약과 격리

**무엇을 반영 실패로 세는가.**

| 상황 | 반영 실패 | 사유 코드 |
|---|---|---|
| 반영 트랜잭션이 예외로 롤백됨(예: 원장 유일 제약 위반, 도메인 불변식 예외) | 예 | `APPLY_ROLLBACK` |
| 반영 검사의 불변식 위반: `TASK_ATTEMPT_MISMATCH`, `TASK_OPERATION_MISMATCH`(조회 전 검사 포함), `REQUEST_MISMATCH`, `MEMBERSHIP_MISMATCH`, `ATTEMPT_RESOLVED`(작업은 PENDING인데 Attempt가 이미 확정), `PAYMENT_OR_LEG_NOT_OPEN`, 알 수 없는 유형 | 예 | 해당 폐기 사유 |
| 정상 경합: `VERSION_CHANGED`, `OWNER_CHANGED`, `TASK_NOT_PENDING` | 아니오 | — (다른 작업자나 TX2가 처리했다) |
| 처리기의 결제사 조회가 결과 대신 예외를 던짐 | 예 | `INQUIRY_EXCEPTION` |
| 결제사 조회 실패, NOT_FOUND, PENDING, 금액 불일치, 취소 충돌 | 아니오 | 2a의 재예약(`last_outcome`) |

- 어댑터는 timeout, 연결 실패, 4xx/5xx, 검증 실패를 모두 `Failed` 결과로 바꿔 돌려준다(2a). 그러니 조회가 예외를 던진다는 것은 결제사 상태가 아니라 앱 쪽 결함(어댑터 버그, 직렬화 오류 등)이다. 그래서 반영 실패로 센다. (설계자 결정)
- 2a는 `ATTEMPT_RESOLVED`, `MEMBERSHIP_MISMATCH`, `PAYMENT_OR_LEG_NOT_OPEN`을 INFO로 버렸다. 2b에서는 승인·취소 작업 모두 선점 version·owner가 유지된 상태에서 이 사유가 나오면 작업이 남을 이유가 없는 비정상 상태로 보고 실패로 센다. 이 판정은 version·owner 검사 **뒤에** 하므로, 정상 경합은 앞의 `VERSION_CHANGED`/`OWNER_CHANGED`에서 먼저 걸러진다. 2a의 검사 순서(version·owner가 Attempt 상태 검사보다 앞)는 이미 그렇게 돼 있다.

**기록 방법.** 반영 트랜잭션이 롤백되면 그 안에서는 아무것도 남길 수 없다. 그래서 작업자가 반영 실패를 받으면 **별도의 짧은 트랜잭션**(`RecoveryFailureRecorder`)을 연다.
1. 작업을 잠그고, 상태가 PENDING이고 version·lease_owner가 선점 때와 같은지 확인한다. 다르면 아무것도 하지 않는다(그사이 TX2·다른 작업자·운영 재시도가 처리했다. 5.3의 "TX2와 작업 상태").
2. `apply_failure_count + 1`, `last_failure`를 기록한다.
3. 횟수가 `max-apply-failures`(기본 3) 미만이면 `next_run_at = now + 반영 실패 백오프(횟수 기준, 2a와 같은 5초 → 15초 → 1분 → 5분 표와 jitter)`, lease를 비운다. `retry_count`는 바꾸지 않는다(결제사 조회 횟수가 아니므로).
4. 횟수가 상한에 닿으면 `state = PARKED`, `parked_at = now`, lease를 비운다. 커밋 후 WARN을 한 번 남긴다(taskId, taskType, paymentId, attemptId, `last_failure`만).
5. Attempt의 `next_check_at`은 바꾸지 않는다. Attempt를 잠그면 락 순서(Payment → Leg → Attempt → 작업)를 지켜야 하고, 반영이 계속 실패하는 원인이 그 잠금일 수 있기 때문이다. 스케줄의 기준은 작업 행이다(2a 5.3). Attempt `next_check_at`은 UNKNOWN의 CHECK 제약만 만족하면 된다. (설계자 결정)
6. 이 기록 트랜잭션도 실패하면 로그만 남기고 2a 동작(lease 만료 후 재선점)으로 떨어진다.

- 불변식 위반 폐기는 반영 트랜잭션을 롤백하지 않고 끝나므로, 같은 반영 트랜잭션 안에서 바로 기록해도 된다. 빌더는 두 경로를 같은 기록기로 모을지 정한다(7절).
- **연속의 의미**: `apply_failure_count`는 반영 트랜잭션이 커밋될 때마다(확정이든 결제사 미확정 재예약이든) 0이 된다. 그래서 "실패 2회 → 정상 미확정 재예약 → 실패 1회"의 횟수는 1이다.
- 2a의 실행 내 중복 제외는 그대로 둔다. 재예약으로 실패 작업이 다음 실행의 첫 후보가 되지 않으므로 `max-tasks-per-run=1`에서도 공정성 문제가 사라진다.

**격리 중인 결제(리뷰 M-3).** 격리는 작업 행만 바꾸고 Payment·Leg·Attempt는 바꾸지 않는다. 그래서 격리 시점의 상태가 그대로 남는다. 미확정 승인이면 Payment·Leg는 PROCESSING 또는 UNKNOWN, Attempt는 SENDING 또는 UNKNOWN이다. TX1 직후 TX2가 누락되고 반영까지 계속 롤백되면 PROCESSING·SENDING으로 남는다. 미확정 취소면 CANCELING이다. 불변식 위반으로 격리된 경우(예: `ATTEMPT_RESOLVED`)에는 이미 확정된 상태(PAID, FAILED, CANCELED)일 수도 있다. `GET /v1/payments/{id}`는 상태를 그대로 보여 준다. 같은 주문의 새 결제와 같은 결제의 취소는 계속 409/202다.

**알림.** 30분 장기 미확정 알림은 PENDING 작업 선점 때만 판단한다(2a 그대로). PARKED는 격리 시점의 WARN과 운영 API로 드러난다.

### 5.7 운영 API

경로 `/v1/ops/recovery-tasks`. PDF p.3의 `ops` 모듈(`com.paymentlab.ops`)에 둔다.

**인증.** 요청 헤더 `X-Ops-Token`을 설정값 `payment.ops.token`과 상수 시간 비교한다. 운영자 식별을 위해 `X-Operator-Id`(1~64자, 영숫자·`-`·`_`)도 받는다. 둘 중 하나라도 없거나 틀리면 401이다. 설정값이 비어 있으면 운영 API 전체가 401이다(설정 누락 시 열리지 않는다). 토큰은 로그에 남기지 않는다.

**목록 조회** `GET /v1/ops/recovery-tasks`

| 파라미터 | 의미 |
|---|---|
| `state` | PENDING, PARKED, DONE (여러 개 가능) |
| `type` | INQUIRE_AUTHORIZATION, INQUIRE_CANCELLATION |
| `outcome` | `last_outcome` 값 |
| `from`, `to` | 작업 `created_at` 범위(UTC, `from` 이상 `to` 미만). PDF의 "일자별" |
| `page`, `size` | 페이지. `size` 상한 100 |

응답 항목: taskId, taskType, state, paymentId, attemptId, retryCount, applyFailureCount, lastOutcome, lastFailure, nextRunAt, leaseUntil, alertedAt, parkedAt, createdAt, updatedAt. 금액, 외부 거래 ID, 요청 ID는 넣지 않는다. 정렬은 `next_run_at, id`.

**재시도** `POST /v1/ops/recovery-tasks/{id}/retry`

| 작업 상태 | 처리 | 응답 |
|---|---|---|
| PARKED | PENDING, `apply_failure_count = 0`, `next_run_at = now`, `parked_at` 비움. `last_failure`는 남긴다 | 200, 갱신된 작업 |
| PENDING, lease 없음 또는 만료 | `next_run_at = now` | 200 |
| PENDING, 유효한 lease | 바꾸지 않는다 | 409 `TASK_IN_PROGRESS` |
| DONE | 바꾸지 않는다 | 409 `TASK_DONE` |
| 없음 | | 404 |

- 재시도는 **조회 작업만 예약**한다. 승인·취소를 다시 보내지 않고, 운영자가 결과를 정하지도 않는다(PDF p.6).
- 작업 행만 잠근다. Payment·Leg·Attempt는 바꾸지 않는다. 그래서 락 순서 문제가 없다. Attempt `next_check_at`은 작업과 어긋날 수 있지만, 스케줄 기준은 작업 행이다(5.6과 같은 결정).
- `version`이 올라가므로 이미 선점 중인 작업자가 있다면 그 결과는 반영 단계에서 버려진다. 유효한 lease가 있을 때는 409로 막으므로 이 경우는 lease 만료 직후의 경합에서만 생기고, 2a의 "중복 조회 허용" 범위 안이다.
- 반복 요청은 새 복구 작업을 만들지 않는다. 다만 작업 상태에 따라 실행 시각이 다시 바뀌고(`next_run_at`, `version`, 감사 로그 1행 추가), 그사이 작업자가 선점했다면 409가 반환될 수 있다. 멱등 키는 두지 않는다(리뷰 L-1).
- 작업 변경과 감사 로그 기록은 한 트랜잭션이다. 감사 로그 쓰기가 실패하면 작업 변경도 롤백된다.

**감사 로그.** V4에 `ops_audit_log`(id, operator_id, action, target_type, target_id, before_state, after_state, created_at)를 추가한다. 재시도가 작업을 바꾼 경우에만 같은 트랜잭션에서 한 행을 쓴다. 409·404는 남기지 않는다. 감사 로그는 수정·삭제 API가 없다.

### 5.8 2a에서 이월된 항목의 처리

| 항목 | 2b 처리 |
|---|---|
| 반영 실패 작업의 재예약·격리(2a M-1 한계) | 5.6에서 해결 |
| lease 주기 재조회(2a 5.4 한계) | 5.6에서 해결: 재예약과 격리 |
| 문제 작업에 대한 운영 조치 | 5.7 운영 API |
| 선점 실패 행 식별(2a L-1) | 이월(Phase 5). 2b 범위 밖(2절) |
| 잘못 확정된 건의 정정(2a L-2) | 이월(9절) |
| FK 없는 두 컬럼(M-6) | 이월(9절) |

## 6. 검증 시나리오

| 테스트 | Given / When | Then |
|---|---|---|
| 취소 성공 | PAID 카드 결제, 취소 요청 | 200 CANCELED, CANCEL 원장 1건, 순결제액 0, Mock 취소 1회, 작업 DONE |
| **T08a 취소 응답 유실** | Mock이 취소 저장 후 응답 지연(timeout 초과) | 202 CANCELING, 취소 Attempt UNKNOWN, 원장 0건. 작업자 1회 실행 → CANCELED, CANCEL 원장 1건, Mock 취소 호출 1회, 취소 조회 1회 |
| 취소 TX2 실패 | 취소 성공 직후 TX2 예외 | 202 CANCELING, 취소 Attempt SENDING. 시계를 lease 만료 뒤로 → 작업자 → CANCELED, 원장 1건, 취소 호출 1회 |
| 취소 거절 | Mock이 거절 | 422, PAID, 취소 Attempt REJECTED, 원장 변화 없음. 새 키로 다시 취소 → 새 시도(attempt_no 2) |
| 취소 확정 미처리 | 취소 TX1 후 호출 전 중단 | CANCELING. 기한 전 조회 → CANCELING 유지. 기한 후 조회 → NOT_SENT, PAID. 다시 취소 가능. 기한이 지난 원 취소 요청을 Mock에 보내도 취소되지 않음 |
| 취소 금액 불일치 | 조회가 다른 금액의 CANCELED | CANCELING 유지, 원장 0건, `AMOUNT_MISMATCH`, WARN 1회 |
| 미확정 결제 취소 | UNKNOWN·PROCESSING 결제 | 409, 시도 없음 |
| 중복 취소 (같은 키) | 같은 키 재요청 | 현재 상태 응답, 시도 1개 |
| 동시 취소: 호출 중 진입 (M-1) | A의 외부 응답을 `HOLD`로 보류, B(다른 키)가 CANCELING을 읽은 뒤 해제 | B 202, 취소 Attempt 1개, Mock 취소 요청 1회 |
| 동시 취소: 확정 뒤 진입 (M-1) | A 성공 확정 뒤 B / A 거절 확정 뒤 B(새 키) | 200, 시도 1개 / 새 시도(attempt_no 2) 허용 |
| 같은 키 다른 결제 | 같은 키로 다른 paymentId | 409 |
| 취소 후 재결제 | CANCELED 결제의 주문에 새 결제 | 409 |
| Mock 원거래당 취소 하나 | 같은 원거래에 다른 cancelRequestId 두 건 동시 | 하나만 CANCELED, 다른 하나 409 `ALREADY_CANCELED`(Mock 테스트) |
| 취소 판정 경합 | 같은 cancelRequestId로 기한 경계에서 취소와 조회 동시 | 먼저 들어간 행이 두 응답을 결정(Mock 테스트) |
| 동시 작업자 | 작업자 2개가 승인·취소 작업이 섞인 집합을 동시 실행 | 작업마다 조회·반영 1회, 원장 중복 0 |
| 반영 실패 재예약 | 반영이 한 번 롤백 | `apply_failure_count = 1`, `next_run_at` = 백오프, lease 비움, `retry_count` 그대로. 다음 실행에서 성공 → 확정, 횟수 0 |
| 격리 | 반영이 연속 3회 롤백 | PARKED, WARN 1회, 이후 작업자가 선점하지 않음, 다른 작업은 정상 처리 |
| 불변식 위반 격리 | 작업은 PENDING인데 Attempt가 이미 확정(비정상 상태 주입) | 3회 뒤 PARKED. 원장·결제 상태 변화 없음 |
| 정상 경합은 실패 아님 | 선점 후 TX2가 먼저 확정 | 버림, `apply_failure_count` 0 유지 |
| 결제사 미확정은 격리 아님 | 조회 실패가 10회 이상 | PENDING 유지, `retry_count` 증가, 5분 상한 백오프 |
| `max-tasks-per-run=1` 공정성 | A는 계속 반영 실패, B는 정상 | 두 번째 실행에서 B 처리(A가 재예약돼 뒤로 밀림) |
| 운영 조회 | 상태·유형·사유·일자 조합 | 필터·페이지·정렬 일치, 금액·외부 ID 없음 |
| 운영 재시도 | PARKED 작업 retry | PENDING, 횟수 0, 다음 실행에서 처리, 감사 로그 1행 |
| 운영 재시도 거부 | 유효 lease인 PENDING / DONE / 없는 ID | 409 / 409 / 404, 감사 로그 없음 |
| 취소 충돌 | 결제사에서 원거래가 다른 취소로 이미 취소됨(상태 주입) → 앱 취소 409 | CANCELING, 기한이 지난 뒤 조회해도 `CONFLICT`(NOT_FOUND_FINAL 아님), PAID로 돌아가지 않음, WARN 1회 |
| 충돌 + 미전송 (H-1) | 원거래가 다른 취소로 취소된 상태에서 새 취소 TX1 직후 중단, 기한 후 첫 조회 | `CONFLICT`, Mock에 `CONFLICTED` 행, CANCELING 유지, PAID 복귀 없음 |
| 충돌 + 늦은 POST (H-1) | 이미 취소된 원거래에 기한이 지난 새 POST 도착 | `CONFLICTED` 기록(`NOT_PROCESSED` 아님), 후속 조회도 `CONFLICT` |
| 원거래 단위 경합 (H-1) | X의 취소 성공과 Y의 기한 후 조회(tombstone)가 동시 | Y는 `CONFLICT` 또는(Y가 먼저 잠근 경우) `NOT_FOUND_FINAL`이고 이때 X는 정상 성공. 두 판정이 모순되지 않음(Mock 테스트) |
| HOLD 연결 (L-2) | `HOLD` 소비 후 기한을 넘겨 조회, 이어 release | 기한 뒤에도 `PENDING`(tombstone 없음), release 후 정상 판정 |
| PARKED 뒤 TX2 확정 (H-2) | 승인 또는 취소 작업 PARKED, 늦은 TX2 성공 도착 | 확정, 원장 1건, 작업 DONE, `parked_at` 유지, 횟수 0 |
| PARKED 뒤 TX2 Unknown (H-2) | 작업 PARKED, 늦은 TX2 Unknown | Attempt UNKNOWN, 작업 PARKED 유지, 자동 선점 없음 |
| TX2와 기록기 경합 (H-2) | 격리 직전 실패 기록보다 TX2 확정이 먼저 커밋 | DONE 유지, 격리 WARN 없음 |
| 유형·operation 불일치 (M-2) | 승인 Attempt에 `INQUIRE_CANCELLATION` 작업 주입 | 외부 조회 0회, `TASK_OPERATION_MISMATCH` 기록, 상한에서 PARKED |
| 승인 격리 상태 (M-3) | 승인 SENDING에서 반영 연속 롤백 | Payment·Leg PROCESSING, Attempt SENDING 유지, 작업만 PARKED |
| 거절 금액 계약 (M-4) | 요청·조회 거절 응답의 금액 누락 / 불일치 | 누락: 응답 검증 실패(Unknown/Failed), 불일치: 미확정. 둘 다 PAID 복귀 없음 |
| 연속 실패 리셋 | 반영 실패 2회 → 정상 미확정 재예약 커밋 → 반영 실패 1회 | `apply_failure_count = 1`, PENDING |
| 감사 로그 원자성 (L-1) | 운영 retry 중 감사 로그 INSERT 실패 | 작업 변경과 감사 로그 모두 롤백 |
| 조회 예외 | 처리기 조회가 예외를 던짐 | `INQUIRY_EXCEPTION` 실패 기록, 3회 뒤 PARKED |
| 운영 인증 | 토큰 없음·틀림·설정 누락, 운영자 ID 없음 | 401 |
| 2a 회귀 | 리팩터링 Task 후 | 기존 테스트 전부 통과, 단언 변경 없음 |

시간 의존 테스트는 2a 5.6의 도우미로 앱 시계와 Mock 시계를 함께 옮긴다.

## 7. 빌더에게 맡기는 것

- 처리기 인터페이스의 모양과 이름, 공통 검사를 처리기 사이에 공유하는 방법.
- 불변식 위반 폐기와 롤백 실패를 같은 기록기로 모을지, 반영 트랜잭션 안에서 바로 기록할지(5.6). 결과(횟수, 재예약, 격리)는 같아야 한다.
- `max-apply-failures`, 반영 실패 백오프 표의 설정 키 이름. 기본값은 5.6을 따른다.
- 취소 `source_ref`의 정확한 문자열 형식(기존 승인 형식을 따르되 승인과 겹치지 않을 것).
- Mock `mock_cancellation`의 컬럼 세부와 생성 컬럼 구현 방식(MySQL 9.7), 거절 코드 값, 기한 밖 거절의 응답 형식.
- 운영 API 응답 DTO 형식, 페이지 응답 형식, 오류 응답 형식(기존 `PaymentErrorHandler`와 맞출 것).
- 운영 토큰을 테스트에서 주입하는 방법.
- Mock 취소 동작 예약·`HOLD` 해제 admin API의 경로·형식.
- 취소용 도메인 전이 메서드. 기존 `PaymentLeg.attachAttempt`, `Payment.markPaid`, `AttemptResultApplier.unresolved`, 승인 `sourceRef`는 승인 전용이다. 특히 `unresolved`는 Payment·Leg를 UNKNOWN으로 바꾸므로 취소 경로에 쓰면 안 된다.
- `ops_audit_log`의 action·target_type 값 이름.

## 8. 결정 기록에 추가할 것

`decisions.md`에 "Phase 2b 취소 결정" 절을 만들고 다음을 옮긴다: 취소 응답 코드 표(5.3), Leg 활성 시도의 의미 확장(5.2), `U(leg_id, action)`(5.2), CANCELED 주문의 재결제 금지(5.2), `ALREADY_CANCELED`를 Unknown으로 보고 `CONFLICTED` 행으로 고정하는 이유와 원거래 잠금·충돌 우선 판정·조회의 `originalExtTxId`(5.1, 리뷰 H-1), 요청·조회 거절 응답의 금액 계약 통일(5.1, 리뷰 M-4), PARKED 작업에 늦게 도착한 TX2의 처리(5.3, 리뷰 H-2), 작업 유형과 operation 일치 검사(5.5, 리뷰 M-2), 동시 취소의 보장 범위(5.3, 리뷰 M-1), 취소 API의 scope와 소유자 확인 부재(5.3), 조회 예외를 반영 실패로 세는 이유(5.6), 반영 실패의 범위와 격리(5.6), Attempt `next_check_at`을 재예약·운영 재시도에서 바꾸지 않는 이유(5.6, 5.7), 운영 토큰 인증(5.7).

## 9. 이월

- **잘못 확정된 건의 정정**: 결제사 기록 유실로 FAILED가 된 실제 승인 같은 건을 바로잡는 기능. 확정 원장은 수정하지 않고 별도 조정으로 기록한다는 I-06과 함께 설계해야 한다. Phase 4 대사(승인·매입 대조)가 이런 건을 발견하는 경로이므로 Phase 4에서 다시 본다.
- **FK 없는 두 컬럼(M-6)**: 2b는 결제·취소 흐름의 잠금 순서를 바꾸지 않지만, FK 추가가 주문 잠금·결제 삽입 순서와 동시성 인수 테스트(T01·T02)에 미치는 영향을 확인하는 작업은 여전히 독립 과제다. Phase 3 시작 전에 다시 본다.
- **선점 실패 행 식별·적체 감시**: Phase 5.
