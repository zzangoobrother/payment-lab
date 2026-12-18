# Phase 2a 설계 — 미확정 승인 복구

2026-12-18 · 기준 문서: 올리브영 통합결제플랫폼 아키텍처 제안서(PDF p.5–10, p.15, p.17–19), [설계 결정](../../spec/decisions.md), Phase 1 결과(`main` `ee0a375`)

## 1. 의도

Phase 1은 결제를 정확히 만든다. Phase 2a는 **결과를 모르는 결제를 정확히 회복한다.** 결제사가 승인했는지 알 수 없는 시도(SENDING, UNKNOWN)를 결제사에 조회해 확정한다. 확정할 수 없으면 미확정으로 유지하고, 결제사 계약으로 "처리되지 않았음"이 증명될 때만 실패로 닫는다.

이 프로젝트는 포트폴리오다. PDF p.19의 메시지("외부 승인과 내부 원장의 정합성, 미확정 거래 관리")를 실제 코드와 장애 테스트로 증명하는 것이 목적이다. 그래서 정상 흐름보다 **장애 직전·직후의 DB 상태와 외부 거래 수**를 엄격히 검증한다(PDF p.18).

Phase 2는 세 단계로 나눈다. 이 문서는 2a만 다룬다.

| 단계 | 내용 | 검증 |
|---|---|---|
| **2a 복구 (이 문서)** | 결제사 조회, 복구 작업 테이블과 작업자, 확정 미처리 계약 | T03 응답 유실, T04 TX 실패 |
| 2b 취소 | 카드 전액 취소, CANCELING 복구, 운영 API | T08a |
| 2c 라우팅·CB | Mock B, 라우팅 정책, 결제사별 Circuit Breaker | T05 |

2b와 2c는 2a의 조회 포트와 복구 작업 테이블 위에 올라간다.

## 2. 목표 · 비목표 · 반목표

**목표**
- T03 응답 유실: Mock이 승인을 저장한 뒤 응답이 timeout을 넘긴다 → 결제는 UNKNOWN으로 남고, 작업자가 조회해 PAID로 확정한다. 승인 호출 1회, 원장 1건.
- T04 TX 실패: 결제사 승인 직후 TX2가 실패하거나 프로세스가 종료된다 → SENDING이 남고, lease 만료 후 작업자가 조회해 PAID로 확정한다. 재승인 0회, 원장 정확히 1건.
- 확정 미처리: TX1 커밋 후 요청이 결제사에 도착하지 않았다 → 승인 유효 기한이 지난 뒤 조회가 `NOT_FOUND_FINAL`을 돌려주면 Attempt NOT_SENT, 결제 FAILED. 같은 주문을 다시 결제할 수 있다. 단 유효 기한 계약이 적용된 시도(5.1 계약 버전)만 해당한다.
- 여러 작업자가 동시에 돌아도 한 작업의 확정 결과는 최대 한 번만 반영된다. 작업 lease가 유효한 동안의 정상 경합에서는 외부 조회도 작업당 한 번이다. 중복 조회는 두 경우에만 허용한다: lease가 자연 만료돼 다른 작업자가 다시 선점한 경우, 그리고 TX2 Unknown이 선점을 명시적으로 해제해 예약 시각부터 다시 선점된 경우(5.3, 5.4).
- 조회 결과의 금액이 Attempt 금액과 다르면 확정하지 않는다.

**비목표 (이후 단계)**
- 취소, CANCELING 복구, 운영 API(`/v1/ops/recovery-tasks`) → 2b.
- Mock B, 라우팅, Circuit Breaker, Bulkhead → 2c.
- 포인트 예약 해제·보상, RECOVERING 상태 → Phase 3.
- 지표 대시보드와 부하 측정 → Phase 5. 2a의 알림은 운영 로그로만 남긴다.

**반목표 (기술적으로 동작해도 실패로 본다)**
- 조회 실패, NOT_FOUND, PENDING을 실패로 확정하는 것. 유효 기한 계약이 적용된 시도의 `NOT_FOUND_FINAL`만 미처리 확정 근거다.
- 계약 적용 전 시도(LEGACY)를 `NOT_FOUND_FINAL`로 실패 처리하는 것. Phase 1 Mock은 기록을 메모리에만 두었으므로, 새 Mock DB에 기록이 없다는 사실은 과거 승인이 없었다는 증거가 아니다.
- 금액이 다른 외부 거래를 이 시도의 결과로 원장에 반영하거나 FAILED로 닫는 것.
- 복구 중 **새 승인을 보내는 것**. 작업자는 조회만 한다(PDF p.9 "자동 재승인은 하지 않는다").
- 작업자의 늦은 갱신이 이미 확정된 결과를 덮어쓰는 것.
- 같은 외부 거래로 원장이 두 번 생기는 것.
- 결제사 호출 중에 트랜잭션이나 DB 락을 잡고 있는 것.

## 3. 제약 (Phase 1에서 이어짐)

- 결제사 호출은 트랜잭션 밖. 락 순서는 Payment → Leg → Attempt, 그 뒤에 recovery_task.
- 검증을 통과한 APPROVED/DECLINED, 그리고 2a에서 추가하는 `NOT_FOUND_FINAL`만 확정 근거다. 그 외는 모두 미확정이다.
- authToken, 예외 메시지, 요청 본문, 결제사 응답 값은 로그와 오류 응답에 남기지 않는다.
- 스키마는 Flyway V3부터 추가한다. V1, V2는 수정하지 않는다.
- 시각은 주입된 `Clock`에서 트랜잭션마다 한 번 읽는다.
- 원장 `source_ref` 유일 제약이 중복 반영의 최종 방어다.

## 4. 접근 방식

### 4.1 NOT_FOUND 처리

| 안 | 내용 | 결정 |
|---|---|---|
| A. 계속 미확정 | NOT_FOUND와 조회 실패 모두 UNKNOWN 유지, 30분 초과 시 운영자 판단 | 기각. 결제사에 도착하지 않은 결제 때문에 주문이 영구히 409로 묶인다 |
| **B. 확정 미처리 계약** | 결제사가 "요청 시각으로부터 N분이 지난 승인은 받지 않는다"를 보장한다. 기한이 지난 뒤의 NOT_FOUND는 확정 미처리다 | **채택.** PDF p.6의 "지연 가능한 NOT_FOUND"와 "최종 미처리"를 구분하고, P-2(UNKNOWN→FAILED는 근거가 있을 때만)를 결제사 계약으로 충족한다 |

### 4.2 복구 대상 관리

| 안 | 내용 | 결정 |
|---|---|---|
| A. Attempt 직접 스캔 | `payment_attempt`에 작업자 lease·version을 넣고 상태로 대상을 찾는다 | 기각. Attempt가 아닌 복구 작업(Phase 3 보상)과 운영 API(2b)를 넣을 때 구조를 다시 만들어야 한다 |
| **B. `recovery_task` 테이블** | 복구 작업을 별도 행으로 둔다(PDF p.5 스키마). TX1에서 SENDING과 함께 만든다 | **채택.** 작업자 lease와 Attempt 상태가 분리되고, 2b·Phase 3가 같은 테이블을 쓴다. TX1 직후 종료(T04)도 별도 탐색 없이 같은 경로로 복구된다 |

Spring Batch는 제외한다. PDF p.15가 "복구 폴링은 단순 scheduler 먼저"로 정했다.

## 5. 설계

### 5.1 결제사 조회 계약 (Mock A)

**승인 요청에 요청 시각을 추가한다.** `POST /v1/authorizations` 본문에 `requestedAt`(ISO-8601 UTC)을 넣는다. 앱은 Attempt의 `created_at`을 보낸다.

**요청 시각의 정밀도.** TX1은 `Clock`을 한 번 읽어 **마이크로초 단위로 절삭**한 값을 Attempt `created_at`으로 저장하고, 같은 값을 최초 승인의 `requestedAt`으로 보낸다. 복구 조회는 DB에 저장된 `created_at`(DATETIME(6))을 UTC로 보낸다. 그래서 승인과 조회가 항상 같은 `requestedAt`을 전달한다. Java `Instant`의 나노초 값과 DB 재조회 값이 달라지는 것을 막기 위해서다.

**만료 경계.** 만료 조건은 `now - requestedAt > window`다. 정확히 기한과 같은 시각은 유효하고, 그보다 1μs 뒤부터 만료다. Mock의 승인 판정과 조회 판정이 같은 규칙을 쓴다.

**조회 API의 상태 변경과 메서드·캐시 정책.** `GET /v1/authorizations/{requestId}?requestedAt=`는 기록이 없고 기한이 지났으면 NOT_PROCESSED 행을 저장해 `NOT_FOUND_FINAL`로 확정한다(상태를 바꾸는 GET). 그래서 HEAD는 405(`Allow: GET`)로 막아 본문 없는 호출이 확정을 만들지 못하게 하고, 정상 GET 응답에는 `Cache-Control: no-store`를 붙인다. `requestedAt`은 조회 쿼리와 승인 본문 모두 ISO-8601 UTC 문자열(`Instant.parse`)만 받는다. 숫자 epoch, RFC 1123, 빈 문자열은 저장소 호출 전에 400이다.

**계약 버전.** 유효 기한 계약이 적용된 시도를 구분하기 위해 `payment_attempt`에 `gateway_contract` 컬럼을 추가한다(V3).

| 값 | 대상 | `NOT_FOUND_FINAL`의 의미 |
|---|---|---|
| `LEGACY` | V3 적용 시점에 이미 있던 Attempt (V3의 기본값) | 확정 근거가 아니다. Phase 1 Mock은 기록을 메모리에만 두었으므로 Mock 재시작 뒤 새 DB에 기록이 없다고 해서 승인이 없었다는 뜻은 아니다 |
| `WINDOWED` | V3 이후 TX1이 만드는 Attempt (TX1이 명시) | 확정 미처리 |

- 배포 순서: 아래 "중단 배포" 절차를 따른다. 앱이 `WINDOWED`로 표시한 시도는 항상 새 Mock 계약 아래에서 전송된다.

**배포 순서(중단 배포).** 새 Mock은 `requestedAt`을 필수로 요구하므로(누락 시 400) 구버전 앱이 결제 유입을 유지한 채 Mock만 먼저 교체하면 구버전 요청이 모두 400으로 거절된다. 따라서 다음 순서로 중단 배포한다.

1. 신규 결제 유입을 차단하고, 진행 중인 승인 요청과 TX2가 모두 끝났는지 확인한다.
2. 기존 미확정 거래를 확인해 별도로 추적한다. 메모리 기록이 사라진 기존 거래는 새 DB에 기록이 없다는 이유만으로 실패 처리하지 않는다.
3. 새 Mock을 배포하고 DB 마이그레이션 완료와 준비 상태(`GET /admin/stats` 200)를 확인한다.
4. `requestedAt`을 전송하는 앱으로 교체하고, 구버전 인스턴스가 더 이상 승인 요청을 보내지 않는지 확인한 뒤 결제를 재개한다.

무중단 배포가 필요하다면 먼저 구버전 요청을 처리하는 별도의 LEGACY 계약을 정의해야 한다. `requestedAt`이 없는 요청에 현재 시각을 채워 WINDOWED로 취급하지 않으며, 누락은 계속 400이다.

- 기존 데이터는 보존한다(초기화 대안은 택하지 않는다). V3는 기존 SENDING/UNKNOWN Attempt에 작업 행을 만들되 `LEGACY`로 남긴다.

**승인 유효 기한.** Mock 설정값 `authorization-window`(기본 5분, 테스트에서는 짧게)를 둔다. Mock은 자기 시계로 `now - requestedAt > window`인 승인 요청을 승인하지 않고 거절 응답을 돌려준다. 이 응답의 HTTP 상태와 본문 형식은 Mock 계약으로 정하되, 앱 어댑터는 Phase 1 규칙대로 200이 아니면 UNKNOWN으로 분류한다(근거: 기한이 지난 요청은 조회가 `NOT_FOUND_FINAL`로 확정한다).

**조회 API.** `GET /v1/authorizations/{requestId}?requestedAt=...`

| 결과 | 의미 | 앱의 처리 |
|---|---|---|
| `APPROVED` + extTxId + amount | 승인 기록 있음 | 금액이 Attempt와 같으면 확정: PAID |
| `DECLINED` + declineCode + amount | 거절 기록 있음 | 금액이 Attempt와 같으면 확정: FAILED |
| `NOT_FOUND` | 기록 없음, 아직 기한 안 | 미확정 유지 |
| `NOT_FOUND_FINAL` | 기록 없음, 기한 지남 → 이후 도착해도 승인하지 않음 | `WINDOWED`면 확정: NOT_SENT, FAILED. `LEGACY`면 미확정 유지 |
| `PENDING` | 받았지만 처리 중 | 미확정 유지 |

**금액 검증.** Mock은 APPROVED·DECLINED 조회 응답에 저장된 원 요청 금액(`amount`, 원 단위 정수)을 넣는다. `NOT_FOUND`, `NOT_FOUND_FINAL`, `PENDING`에는 금액이 없다(조회로 만든 `NOT_PROCESSED` 행은 금액을 모를 수 있다). 책임은 이렇게 나눈다.
- 어댑터: 상태별 필수 필드로서 `amount`가 있고 양의 JSON 정수인지 검증한다. 누락·타입 오류는 조회 실패(`Failed`)다. 결과 타입 `Approved`, `Declined`는 `Money amount`를 담는다.
- 작업자 반영: 잠근 Attempt의 `amount`와 조회 결과의 금액을 비교한다. 다르면 아무것도 확정하지 않고 미확정으로 남긴다(원장 생성과 FAILED 전이를 모두 막는다). 작업의 `last_outcome`을 `AMOUNT_MISMATCH`로 기록하고, 다른 값에서 이 값으로 바뀔 때마다(재진입마다) 커밋 후 운영 로그에 WARN을 한 번 남긴다(paymentId, attemptId만. 금액과 extTxId는 넣지 않는다). 불일치가 연속되면 추가 WARN은 없다. `AMOUNT_MISMATCH → INQUIRY_FAILED → AMOUNT_MISMATCH`처럼 다시 들어오면 그사이 결제사가 다른 답을 준 새 정보이므로 다시 경고한다. 불일치가 오래 지속되는 상황은 30분 장기 미확정 알림이 별도로 알린다. 작업 생애 최초 1회만 경고하려면 별도 영속 필드와 마이그레이션이 필요하므로 택하지 않았다(Task 7 Codex 리뷰 M-3).
- 이 비교가 필요한 이유: Mock은 같은 requestId에 다른 금액이 오면 409를 돌려주고, 앱은 이를 UNKNOWN으로 둔다. 이때 조회에서 requestId와 extTxId만 확인하면 결제사에만 있는 다른 금액의 거래를 이 결제로 기록할 수 있다. 앱의 `(provider, merchant_request_id)` 유일 제약은 앱 내부 중복만 막고 외부 거래와의 충돌은 막지 못한다.

- 유효 기한 판정과 승인 거부는 **둘 다 Mock 시계와 같은 `requestedAt`**으로 한다. 그래서 두 시스템의 시계가 어긋나도 Mock의 두 판정은 서로 모순되지 않는다.
- **판정은 requestId 행 하나로 원자적으로 확정한다.** (설계자 결정, 빌더 점검에서 발견한 경합을 막기 위함) Mock의 승인 기록 테이블은 requestId가 유일하며, 상태는 `APPROVED`, `DECLINED`, `NOT_PROCESSED` 중 하나다.
  - 승인 요청이 기한 안이면 `APPROVED` 또는 `DECLINED` 행을 넣는다.
  - 승인 요청이 기한 밖이면 `NOT_PROCESSED` 행을 넣고 승인하지 않는다(거절 응답). `DECLINED`로 기록하지 않는다. 결제사가 판단한 거절이 아니기 때문이다.
  - 조회 시 행이 없고 기한 밖이면 `NOT_PROCESSED` 행을 넣은 뒤 `NOT_FOUND_FINAL`을 돌려준다(tombstone). 행이 없고 기한 안이면 아무것도 쓰지 않고 `NOT_FOUND`다.
  - 행 삽입이 유일 제약에 걸리면 이미 있는 행을 다시 읽어 그 상태로 응답한다. 그래서 "기한 직전 승인"과 "기한 직후 조회"가 동시에 와도 먼저 들어간 행 하나가 둘 모두의 답이 된다. `NOT_PROCESSED` 행이 있는 requestId로 승인이 오면 승인하지 않는다.
  - 조회는 `NOT_PROCESSED` 행이면 `NOT_FOUND_FINAL`, 승인·거절 행이면 그 결과를 돌려준다.
- 조회 응답의 검증은 Phase 1 승인 응답과 같은 엄격 규칙을 따른다(HTTP 200, Content-Type, 중복 키·타입 검사, requestId 일치, 상태별 필수 필드, UTF-8 디코딩). 검증 실패와 4xx/5xx, timeout은 "조회 실패"로 미확정 유지다.
- PDF p.6은 `inquire(requestId)`만 정의한다. `requestedAt` 인자는 확정 미처리 판정을 위해 이 프로젝트가 더한 것이다.

**영속화.** Mock은 승인 기록을 자기 DB에 저장한다. 같은 MySQL 컨테이너에 별도 데이터베이스 `mockpg`를 만든다. Mock이 재시작돼도 조회 근거가 남는다. `requestId` 유일 제약으로 멱등을 보장하고, 같은 requestId에 다른 금액이면 지금처럼 409다.

**포트.** `PaymentGateway`에 `InquiryResult inquire(InquiryRequest request)`를 추가한다. `InquiryRequest`는 provider, merchantRequestId, requestedAt이다. `InquiryResult`는 sealed 타입으로 `Approved(extTxId, amount)`, `Declined(declineCode, amount)`, `NotFound`, `NotFoundFinal`, `Pending`, `Failed(reason)`이다. 계약 버전 해석(`LEGACY`의 `NotFoundFinal`)과 금액 대조는 Attempt를 아는 작업자 반영 단계가 맡는다.

### 5.2 상태 기계 변경

**Attempt**: `NOT_SENT`를 추가한다(PDF p.7 "CREATED / NOT_SENT").

| 전이 | 근거 |
|---|---|
| SENDING → SUCCEEDED / REJECTED | Phase 1 TX2, 또는 작업자 조회 APPROVED/DECLINED |
| SENDING → UNKNOWN | TX2 Unknown, 또는 작업자 조회가 미확정(PDF p.7 "lease 만료 시 SENDING을 UNKNOWN으로 옮긴 후 조회") |
| UNKNOWN → SUCCEEDED / REJECTED | 작업자 조회 APPROVED/DECLINED |
| SENDING / UNKNOWN → NOT_SENT | 작업자 조회 `NOT_FOUND_FINAL`, 그리고 Attempt가 `WINDOWED` |

**Payment, Leg**: UNKNOWN → PAID/APPROVED, UNKNOWN → FAILED를 허용한다. 단 **FAILED 전이는 근거 인자를 받는다**(P-2). 근거는 `GATEWAY_DECLINED`(결제사 거절)와 `CONFIRMED_NOT_PROCESSED`(확정 미처리) 둘이다. 근거 없는 FAILED 전이 경로는 남기지 않는다.

근거는 도메인 메서드의 인자 검사에만 쓰고 Payment·Leg에 컬럼으로 저장하지 않는다(설계자 결정). 활성 Attempt의 상태(REJECTED, NOT_SENT)로 사후에 근거를 추적할 수 있어서, 같은 사실을 두 곳에 저장하지 않는다.

**주문**: 결제가 FAILED가 되면 Phase 1 규칙대로 같은 주문의 새 결제를 허용한다.

### 5.3 복구 작업 (`recovery_task`, V3)

| 컬럼 | 의미 |
|---|---|
| `id` | PK |
| `attempt_id` | FK → payment_attempt |
| `task_type` | 2a에서는 `INQUIRE_AUTHORIZATION` |
| `state` | `PENDING`, `DONE` |
| `retry_count` | 미확정 조회 횟수 |
| `next_run_at` | 다음 실행 시각 |
| `lease_owner`, `lease_until` | 작업자 선점 |
| `version` | 늦은 갱신 차단 |
| `alerted_at` | 30분 초과 알림을 한 번만 남기기 위한 표시 |
| `last_outcome` | 마지막 미확정 사유: `NOT_FOUND`, `PENDING`, `INQUIRY_FAILED`, `AMOUNT_MISMATCH`, `LEGACY_NOT_FOUND_FINAL`. 2b 운영 API의 "사유"로도 쓴다 |
| `created_at`, `updated_at` | |

제약: `U(attempt_id, task_type)`, `idx(state, next_run_at)`.

**생성과 종료**
- TX1이 Attempt를 SENDING으로 저장할 때 작업을 `PENDING`, `next_run_at = SENDING lease 만료 시각(+10초)`으로 함께 만든다.
- TX2가 Approved/Declined를 반영하면 같은 트랜잭션에서 작업을 `DONE`으로 바꾼다.
- TX2가 Unknown을 반영하면 작업의 `next_run_at`을 첫 조회 간격(TX2 시각 +5초)으로 **설정**하고(더 늦은 시각이어도 그대로), 작업 lease를 **해제**한다. version이 올라가므로 이미 선점 중이던 작업자의 결과는 반영 단계에서 버려지고, 작업은 새 예약 시각부터 다시 선점된다. `retry_count`는 바꾸지 않는다(Task 5 결정).
- Attempt의 `next_check_at`은 작업의 `next_run_at`과 같은 값으로 맞춘다(V2의 CHECK 제약 유지). 스케줄링의 기준은 작업 행이다.
- V3는 마이그레이션 시점에 이미 SENDING/UNKNOWN인 Attempt에 대해 작업 행을 만든다(기존 데이터 보정). 이 Attempt들은 `gateway_contract = LEGACY`다.
- V3는 `payment_attempt.gateway_contract`(기본 `LEGACY`)를 추가한다. 앱 엔티티는 새 Attempt에 `WINDOWED`를 명시한다.
- `payment_attempt (status, lease_until)` 인덱스(Phase 1 최종 리뷰의 착수 조건)는 작업 테이블이 대상 탐색을 맡으므로 만들지 않는다.

### 5.4 작업자

PDF p.9의 "Claim · 짧은 TX → 조회 · TX 밖 → 결과 반영 · 짧은 TX → 완료 또는 재예약"을 따른다.

한 번의 실행은 **작업을 한 건씩** 처리한다. 선점 → 조회 → 반영을 한 건 끝낸 뒤 다음 작업을 선점하고, 실행당 최대 처리 건수까지 반복한다. 여러 건을 한꺼번에 선점하면 앞의 작업을 처리하는 동안 뒤 작업의 lease가 만료돼 다른 작업자와 중복 조회가 생기기 때문이다.

1. **선점 (짧은 TX)**: `state = PENDING AND next_run_at <= now AND (lease_until IS NULL OR lease_until < now)`인 작업을 `next_run_at` 순으로 한 건 `FOR UPDATE SKIP LOCKED`로 읽는다. `lease_owner`, `lease_until = now + 작업 lease`, `version + 1`을 쓴다. 같은 트랜잭션에서 30분 초과 알림 여부를 판단한다(아래). 커밋한다.
2. **조회 (TX 밖)**: 작업의 Attempt로 `gateway.inquire`를 호출한다. 이 시점에 락과 트랜잭션은 없다.
3. **반영 (짧은 TX)**: Payment → Leg → Attempt → recovery_task 순서로 잠근다. 작업이 `PENDING`이고 `version`과 `lease_owner`가 선점 때와 같은지, Attempt가 SENDING/UNKNOWN인지, Phase 1 TX2와 같은 소속·활성 시도 검사를 통과하는지 확인한다. 잠근 작업의 `attempt_id`가 반영할 Attempt와 같은지, 조회 요청의 provider·merchantRequestId·requestedAt이 잠근 Attempt의 provider·merchantRequestId·created_at과 같은지도 확인한다(작업과 다른 결제의 결과가 섞이는 것을 막는다. Task 7 Codex 리뷰 M-2). 하나라도 다르면 **아무것도 바꾸지 않는다**: Payment, Leg, Attempt 상태, 원장, `retry_count`, `next_run_at`, `last_outcome` 모두 그대로다(그사이 TX2나 다시 선점한 작업자가 처리했다).
4. **결과별 처리** (금액 대조와 계약 버전 해석 포함)

| 조회 결과 | 조건 | Attempt | Leg | Payment | 원장 | 작업 |
|---|---|---|---|---|---|---|
| Approved | 금액 일치 | SUCCEEDED | APPROVED | PAID | 1건 (`source_ref` 유일) | DONE |
| Declined | 금액 일치 | REJECTED | FAILED | FAILED (`GATEWAY_DECLINED`) | 없음 | DONE |
| NotFoundFinal | `WINDOWED` | NOT_SENT | FAILED | FAILED (`CONFIRMED_NOT_PROCESSED`) | 없음 | DONE |
| Approved / Declined | 금액 불일치 | UNKNOWN | UNKNOWN | UNKNOWN | 없음 | 재예약, `last_outcome = AMOUNT_MISMATCH` |
| NotFoundFinal | `LEGACY` | UNKNOWN | UNKNOWN | UNKNOWN | 없음 | 재예약, `last_outcome = LEGACY_NOT_FOUND_FINAL` |
| NotFound / Pending / Failed | | UNKNOWN | UNKNOWN | UNKNOWN | 없음 | 재예약, `last_outcome` = 해당 사유 |

"재예약"은 `retry_count + 1`, 다음 실행 시각을 백오프로 정하고 lease를 비운다는 뜻이다. 미확정 행들은 주문의 활성 결제로 남아 있으므로 같은 주문의 새 결제는 계속 409다.

**작업 lease와 중복 조회의 보장 범위**
- 작업 lease 길이는 "조회 최대 시간(connect + read timeout) + 반영 트랜잭션 시간 + 실행 지연"에 여유를 둔 값으로 정한다. 한 건씩 처리하므로 선점 건수와 무관하다. 기동 시 결제사별 connect + read timeout의 최댓값이 작업 lease 이상이면 WARN을 남긴다(기동 실패는 아니다. 조회 중 lease가 만료되면 다른 작업자가 다시 조회해 중복 조회가 늘기 때문이다. Task 7 Codex 리뷰 L-2).
- 한계: 반영 트랜잭션이 매번 롤백되거나(예: 원장 유일 제약 위반), 반영 검사에서 계속 버려지는 PENDING 작업(예: Attempt는 이미 확정됐는데 작업이 남은 비정상 상태)은 재예약되지 않으므로 5분 상한 백오프가 아니라 작업 lease가 끝날 때마다 다시 조회된다. 정상 불변식(TX2가 확정과 작업 완료를 같은 트랜잭션에서 처리)에서는 두 번째 경우가 생기지 않는다. 이런 작업은 30분 알림으로 드러나며, 운영 조치는 2b 운영 API에서 다룬다. 같은 실행 안에서 이런 작업이 처리 한도를 독점하지 않도록, 작업자는 한 실행에서 선점한 작업을 다음 선점 후보에서 제외한다(Codex 최종 리뷰 M-1). `max-tasks-per-run=1`이면 실행 사이의 공정성은 보장하지 않는다.
- 운영 전제와 점검: `WINDOWED` 확정 미처리 판정은 결제사 승인 기록의 연속 보존을 전제로 하고, 선점 실패는 반영 실패와 달리 그 실행 전체를 끝낸다. 대응 절차는 README "결제사 승인 기록 보존 전제"와 "복구 작업 점검"에 있다(Codex 최종 리뷰 L-1·L-2).
- lease가 유효하고 선점 권한이 유지되는 동안 다른 작업자는 그 작업을 선점하지 못한다. 그래서 정상 경합에서 외부 조회는 작업당 한 번이다.
- 다음 두 경우에는 **중복 조회를 허용한다**.
  - 작업자가 멈춰 lease가 자연 만료되면 다른 작업자가 다시 선점하고 조회한다.
  - TX2 Unknown이 선점을 명시적으로 해제하면(5.3), 기존 lease 만료 시각보다 이른 새 예약 시각부터 다른 작업자가 다시 선점하고 조회한다.
- 중복 조회가 안전한 이유: 조회는 새 승인을 만들지 않는다. Mock 조회는 기한이 지났고 기록이 없으면 `NOT_PROCESSED`를 저장하지만, 같은 requestId에 대해서는 먼저 저장된 판정을 재사용하고 기본키가 중복 행을 막으므로 두 조회의 답이 서로 다르지 않다. 앱에서는 이전 작업자의 늦은 결과가 3단계의 version·lease_owner 검사에서 버려지므로(Task 7에서 구현), 확정 결과의 반영은 최대 한 번이고 상태·재예약 값·원장도 바뀌지 않는다.

- **다음 조회 간격**: `retry_count` 기준 5초 → 15초 → 1분 → 5분(상한). 각 간격에 ±20% jitter를 섞는다.
- **30분 초과 알림**: 결과 반영과 **독립적으로** 판단한다. 선점 트랜잭션에서 Attempt `created_at` 후 30분이 지났고 `alerted_at`이 비어 있으면 `alerted_at`을 기록하고, 커밋 후 운영 로그에 WARN을 한 번 남긴다. 반영 트랜잭션이 매번 롤백되는 장애(예: 원장 유일 제약 위반)에서도 알림이 남는다. 기존 데이터 보정 작업도 Attempt `created_at`을 기준으로 한다. 로그에는 paymentId, attemptId, retryCount, 경과 시간, `last_outcome`만 넣는다. 작업은 계속 5분 간격으로 조회한다.
  - 한계: `alerted_at` 커밋 직후 로그를 쓰기 전에 프로세스가 종료되면 그 알림 로그는 남지 않는다. `alerted_at`은 기록돼 있으므로 다시 남기지 않는다. 지표 기반 감시(Phase 5)로 보완한다.
- **실행**: 앱 안의 `@Scheduled` 폴링. "한 번 실행" 메서드는 `Propagation.NEVER`로 상위 트랜잭션 안에서 호출되는 것을 거부한다(합류하면 선점 잠금을 쥔 채 결제사를 호출하고, 한 작업의 실패가 다른 작업까지 롤백시키기 때문이다. Task 7 Codex 리뷰 M-1). 주기, 실행당 최대 처리 건수, 작업 lease 길이는 설정값이다. 테스트에서는 스케줄을 끄고 "한 번 실행" 메서드를 직접 호출한다.
- **늦은 TX2와의 경합**: 작업자가 Attempt를 UNKNOWN으로 바꾼 뒤 TX2가 늦게 도착하면 TX2는 SENDING이 아니므로 무시한다(Phase 1 규칙). 결과는 작업자의 다음 조회가 확정한다. TX2가 먼저 확정하면 작업이 DONE이 되고 version이 바뀌므로 작업자의 반영은 버려진다.

### 5.5 Phase 1에서 이월된 착수 조건

- **결제사 응답 크기 상한**: 승인과 조회 응답 모두에 적용한다. 상한을 넘으면 승인은 Unknown, 조회는 Failed다.
- **전체 호출 시간 상한**: Phase 1 최종 리뷰에서 spring-web의 read timeout이 본문 읽기까지 끊는 것을 확인했다. 2a에서는 이 동작을 "헤더 수신 후 본문 정지" 테스트로 고정한다.
- 복구 작업자의 락 순서와 상태 검사 → 5.4에 반영.
- UNKNOWN→FAILED 근거 → 5.2에 반영.
- **FK 없는 두 컬럼(M-6)**: `idempotency_request.payment_id`, `orders.active_payment_id`의 FK는 2a에서 추가하지 않는다(설계자 결정). 2a의 V3는 복구 스키마에 집중하고, FK 추가는 주문 잠금·결제 삽입 순서와 동시성 인수 테스트에 미치는 영향을 따로 확인해야 하기 때문이다. `decisions.md`에 이월 사유를 적고 2b 이후에 다시 본다.

### 5.6 테스트 시각 정렬

앱의 요청 시각(`requestedAt` = Attempt `created_at`, 주입된 `Clock`)과 Mock의 유효 기한 판정 시계가 테스트에서 같은 기준을 써야 한다. Phase 1 테스트는 앱 `Clock`을 과거의 고정 시각으로 두는데, 그대로면 Mock이 모든 승인을 기한 밖으로 거부한다. (설계자 결정)

- Mock의 시각은 주입 가능한 `Clock`으로 읽고, **테스트 전용 admin API로 Mock 시각을 지정**할 수 있게 한다(기존 `/admin` 통계·초기화 API 옆). 운영 프로필에서는 이 API를 끈다.
- 앱 테스트는 조정 가능한 테스트 `Clock` 하나를 두고, 시각을 바꾸는 테스트 도우미가 **앱 시계와 Mock 시계를 함께** 옮긴다. 테스트마다 초기화 시 두 시계를 같은 시각으로 맞춘다.
- 그래서 "기한 이전 조회 → UNKNOWN, 시계를 기한 뒤로 옮긴 뒤 조회 → NOT_SENT"를 실제 대기 없이 같은 Attempt로 재현한다.
- Phase 1 테스트 중 앱 `Clock`을 고정하는 테스트는 이 도우미로 바꾼다. 단언하는 내용은 바꾸지 않는다.

## 6. 검증 시나리오

| 테스트 | Given / When | Then |
|---|---|---|
| T03 응답 유실 | `mock-delay-3000`(승인 저장 후 응답 지연) | 응답 202 UNKNOWN, 원장 0건. 작업자 1회 실행 → PAID, 원장 1건, Mock 승인 호출 1회, 조회 1회 |
| T04 TX 실패 | 승인 성공 직후 TX2 실패(프로세스 종료 대신 TX2 예외로 재현) | 202 PROCESSING, Attempt SENDING. 시계를 lease 만료 뒤로 → 작업자 실행 → PAID, 원장 1건, 승인 호출 1회(재승인 0) |
| 확정 미처리 | TX1 커밋 후 결제사 호출 전에 중단 | Attempt SENDING, Mock 기록 없음. 기한 이전 조회 → UNKNOWN 유지. 기한 이후 조회 → NOT_SENT·FAILED. 같은 주문의 새 결제 → 201 PAID. 기한이 지난 원 요청을 Mock에 보내면 승인되지 않음 |
| 조회 실패 | Mock 조회가 500 또는 연결 거부 | UNKNOWN 유지, `retry_count` 증가, 다음 시각 = 백오프 |
| 동시 작업자 | 작업자 2개가 lease 유효 범위 안에서 같은 작업 집합을 동시에 실행 | 작업마다 조회와 반영이 정확히 한 번, 원장 중복 0 |
| 늦은 TX2 | 작업자가 UNKNOWN으로 바꾼 뒤 TX2 도착 | TX2 무시, 다음 조회로 확정 |
| 30분 알림 | 생성 후 30분 지난 PENDING 작업 | WARN 로그 1회, `alerted_at` 기록, 조회 계속 |
| 기존 데이터 보정 | V3 적용 전 SENDING/UNKNOWN Attempt | V3 적용 후 작업 행 존재, `gateway_contract = LEGACY` |

리뷰(`docs/superpowers/reviews/2026-12-18-phase2a-recovery-design-review.md`)에서 추가한 시나리오:

| 우선순위 | 시나리오 | 기대 결과 |
|---|---|---|
| P0 | **LEGACY 기록 유실**: Phase 1 방식으로 승인 후 TX2 실패, Mock 기록 유실, V3 보정 후 기한 경과 | 조회 `NOT_FOUND_FINAL`이어도 UNKNOWN 유지, `last_outcome = LEGACY_NOT_FOUND_FINAL`, 원장 0건, 같은 주문 새 결제 409 |
| P0 | **WINDOWED 미전송**: TX1 후 전송 중단, 기한 경과 | NOT_SENT, FAILED, 같은 주문 새 결제 허용(위 "확정 미처리"와 같은 검증) |
| P0 | **금액 충돌**: 결제사에 같은 requestId로 다른 금액의 승인이 있고 앱 요청은 409 → UNKNOWN, 조회 APPROVED(다른 금액) | UNKNOWN 유지, 원장 0건, `last_outcome = AMOUNT_MISMATCH`, WARN 1회(금액·extTxId 없음), 같은 주문 새 결제 409 |
| P1 | **lease 만료 후 재선점**: 작업자 A 조회 중 lease 만료, B가 재선점해 확정, 뒤이어 A의 미확정 결과 도착 | 작업 DONE 유지, 원장 1건, `retry_count`·`next_run_at` 변화 없음 |
| P1 | **선점 후 TX2 선확정**: 작업자 선점 뒤 TX2가 먼저 승인 확정, 작업자 결과 도착 | TX2 결과 유지, 원장 1건, 작업 DONE |
| P1 | **반영 반복 롤백 중 알림**: 결과 반영이 매번 롤백되고 30분 경과 후 여러 번 선점 | WARN 1회, `alerted_at` 유지, 복구 계속 |
| P1 | **Mock 재시작**: 새 Mock이 승인 저장 후 같은 DB로 재시작 | 같은 extTxId와 금액으로 조회, 재승인 없음 |
| P2 | **requestedAt 정밀도**: 나노초가 있는 시각으로 TX1 수행 후 DB에서 다시 읽어 조회 | 승인과 조회가 같은 `requestedAt`을 전송 |
| P2 | **만료 경계**: 기록 없는 서로 다른 requestId로 정확히 기한 시각과 그 1μs 뒤를 각각 시험 | 기한 시각: 승인 가능, 조회 `NOT_FOUND`. 1μs 뒤: 승인 불가, 조회 `NOT_FOUND_FINAL` |

시간 의존 테스트는 실제 대기 대신 5.6의 도우미로 앱 시계와 Mock 시계를 함께 옮긴다.

추가 검증:
- **Mock 판정 경합**: 같은 requestId로 기한 경계에서 승인과 조회가 동시에 오면, 둘 중 먼저 들어간 행이 두 응답을 모두 결정한다. "조회는 NOT_FOUND_FINAL인데 승인은 APPROVED"인 조합이 나오지 않는다(Mock 단위·통합 테스트).
- **기한 밖 승인 요청**: Mock은 `NOT_PROCESSED`를 기록하고 승인하지 않는다. 이후 조회는 `NOT_FOUND_FINAL`이다.

## 7. 빌더에게 맡기는 것

- Mock DB 접근 방식(JdbcTemplate, JPA)과 Mock 쪽 마이그레이션 도구.
- 기한이 지난 승인 요청에 대한 Mock 응답의 HTTP 상태와 본문(앱은 200이 아니면 Unknown).
- 작업자의 주기, 실행당 최대 처리 건수, 작업 lease 길이의 기본값(5.4의 lease 산정 원칙을 따른다).
- jitter 구현과 테스트에서 jitter를 고정하는 방법.
- 조정 가능 테스트 `Clock`의 형태와 Mock 시각 지정 admin API의 경로·형식. Phase 1의 순차 stub 방식이 깨지기 쉽다는 리뷰 지적을 반영한다.
- Mock DB를 Testcontainers에서 연결하는 방식(같은 MySQL 컨테이너의 `mockpg` 데이터베이스, 네트워크 별칭), Mock 조회 횟수 통계와 초기화.
- 응답 크기 상한 값.
- 조회 응답의 사유 코드 이름(`Failed(reason)`). 새 코드는 `decisions.md` 사유 표에 추가한다.
- `GET /v1/payments/{id}`는 상태를 그대로 보여 준다. 2a에서 응답 형식은 바꾸지 않는다.
