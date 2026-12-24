# Phase 4a 설계 — 매입 청구, 원천 적재, 승인·매입 대사

2026-12-23 작성, 2026-12-24 범위 축소 · 기준 문서: `~/Downloads/올리브영_통합결제플랫폼_아키텍처_제안서.pdf` p.4(I-05), p.13(SETTLEMENT), p.14(RECONCILIATION), p.15(BATCH PROCESSING), p.18(T09), p.19(Phase 4)

## 1. 목적과 위치

이 프로젝트는 포트폴리오다. PDF p.14의 문장 "합계를 맞추는 것보다 어떤 거래 때문에 차이가 생겼는지 추적할 수 있는 구조가 중요하다"를 코드와 테스트로 증명하는 것이 Phase 4의 목적이다. Phase 1~3은 결제사 응답이 불확실할 때 내부 상태를 어떻게 확정하는지를 다뤘다. Phase 4는 이미 확정된 내부 원장이 결제사의 승인·매입·지급 기록, 은행의 입금 기록과 다를 때 그 차이를 거래 단위로 드러낸다. 고치지는 않는다.

Phase 4는 셋으로 나눈다(사용자 결정). 처음에는 둘(4a 대사, 4b 마감)이었다. 4a 설계서가 Codex 리뷰 4회에서 모두 FAIL이었고 지적이 지급 검증·적재 가시성·재평가 범위에 몰려서, 2026-12-24에 지급·입금 대사를 4b로 떼어 냈다. 떼어 낸 부분의 초안은 커밋 `e15579c`의 이 문서에 남아 있다.

| 단계 | 내용 | 검증 |
|---|---|---|
| Phase 1~3 (완료) | 결제 코어, 복구, 취소, 라우팅, 포인트·복합결제 | T01~T08 |
| **Phase 4a (이 문서)** | Mock의 매입 접수, 매입 청구 전송, 거래 내역·매입 결과 적재, 승인·매입 대사와 이슈 | T09의 승인·매입 부분 |
| Phase 4b | Mock의 지급 그룹, 지급 예정·은행 입금 적재, 수수료 정책, 입금 대사 | T09의 입금 부분(100원 차이, 예정일 이전 대기) |
| Phase 4c | 영업일 마감, 스냅샷, 재실행 해시, 조정 이력, 이슈 수동 종결 | T10, T11 |

## 2. 목표 · 비목표 · 반목표

**목표**
- Mock 결제사가 매입 청구를 접수하고, 자기 승인·취소 기록을 근거로 거래 내역·매입 결과 파일을 내보낸다.
- 앱이 카드 원장 한 줄(`payment_entry`)마다 매입 청구를 정확히 한 번 만들고 Mock에 전송한다. 응답을 잃어도 같은 요청 ID로 다시 보내 확정한다.
- 원천 파일 2종(거래 내역, 매입 결과)을 원본과 함께 적재한다. 같은 파일·같은 행을 다시 넣어도 행이 늘지 않고, 같은 식별자인데 내용이 다르면 덮어쓰지 않는다.
- 승인·매입 대사가 불일치를 `reconciliation_issue`로 남긴다. 기한이 지나지 않은 건은 대기로 구분한다.
- 앞 Phase에서 넘어온 두 건이 이슈로 잡힌다. 결제사에는 승인이 있는데 내부가 실패로 확정한 건(2a·2b 이월), POINT Leg는 FAILED인데 예약이 HELD인 건(Phase 3 이월).
- 운영 API로 작업을 실행하고 이슈를 조회한다.
- PDF p.13 계산 예시의 앞부분(승인 합계 240,000원, 매입 전 취소 30,000원, 순매입 210,000원)을 인수 테스트로 재현한다.

**비목표**
- 지급 예정·은행 입금의 적재, 지급 그룹, 수수료 계산과 정책, 입금 대사, PDF p.13 예시의 뒷부분(수수료 3,150원, 예상 입금 206,850원, 차이 −100원). Phase 4b다.
- 영업일 마감, `settlement_run`/`item`, 스냅샷과 해시, 조정 거래, 정책 변경 후 과거 마감 재현. Phase 4c다.
- 이슈의 수동 종결·사유 기록. 4a의 이슈는 대사로만 상태가 바뀐다(5.7). 수동 종결은 4c다.
- 결제·포인트 상태를 바꾸는 정정(잘못 실패 처리된 승인의 환불, 이상 예약 해제). 사용자 결정으로 이월한다.
- 스케줄 실행. 4a의 작업은 운영 API로만 실행한다.
- 다중 가맹점, 다중 통화, 부분 취소, 10만 건 성능 측정(Phase 5), Spring Batch(사용자 결정).

**반목표 (기능이 동작해도 이것이 생기면 실패다)**
- 대사·적재·청구가 `payment*`, `point_*`, `orders`, `recovery_task` 행을 바꾸는 것. settlement는 이 테이블들을 읽기만 한다.
- 재실행 때문에 청구·원천 레코드·이슈가 늘어나는 것. 같은 원장 한 줄이 두 번 매입되는 것.
- 결제사가 접수했을 수 있는 청구를 보내지 않은 것으로 확정하는 것.
- 같은 식별자의 원천 행이 다른 내용으로 다시 왔을 때 기존 값을 덮어써 차이가 사라지는 것(PDF p.15 "단순 UPSERT로 덮지 않고 검증 이슈를 생성").
- 기한 전 건을 불일치로 올리는 것, 기한이 지난 건이 대기에 남아 묻히는 것. 모든 대기에는 기한이 있다.
- 원천이 통째로 오지 않아 평가할 대상이 없다는 이유로 이슈가 0건인 것.
- 청구 응답 유실(timeout, 5xx)을 거절로 확정하는 것(PDF p.6 "4xx/5xx만으로 외부 승인 실패를 확정하지 않는다"와 같은 원칙).
- 이슈 행을 지우는 것. 해소된 이슈도 행은 남는다.

## 3. 제약 (Phase 1~3에서 이어짐)

- 불변식 I-01~I-06을 그대로 지킨다. 4a가 새로 기대는 것은 I-05(같은 외부 참조는 내부에 최대 1회 반영)이고, I-06(확정 스냅샷 불변)은 4c에서 검증한다. 4a는 `payment_entry`를 읽기만 하므로 확정 원장 불변을 깨지 않는다.
- 2a 순서 원칙: 외부 호출은 트랜잭션 밖에서 한다. 청구 전송도 "상태 커밋 → 트랜잭션 밖 호출 → 결과 반영"이다. PDF p.15 "외부 전송을 chunk 트랜잭션에 묶지 않는다".
- 시각은 모두 UTC `DATETIME(6)`로 저장한다. 영업일만 한국 시간으로 자른다(5.2).
- 금액은 `Money`(0 이상)다. 부호가 필요한 값(이슈의 차이 금액)은 DB의 부호 있는 `BIGINT` 컬럼에 두고 도메인에서는 별도 타입이나 `long`으로 다룬다. 비율은 `BigDecimal`이다.
- 패키지 의존: `settlement` → `gateway.port`, `shared`만 import한다. 결제·포인트 데이터는 `settlement.infrastructure`의 읽기 전용 쿼리로 가져온다(도메인 클래스를 import하지 않는다). `payment`, `point`, `recovery`, `gateway`는 `settlement`를 import하지 않는다. `ops` → `settlement`는 허용한다(지금 `ops` → `recovery`와 같다).
- 운영 API는 기존 `/v1/ops/**` 인증(`X-Ops-Token`, `X-Operator-Id`)을 쓴다.
- 테스트는 고정 sleep을 쓰지 않는다. 시각은 앱의 `MutableClock`과 Mock의 `/admin/clock`으로 맞춘다.
- Mock의 장애 주입은 기존 `mockpg.admin.fault-injection-enabled`가 켜졌을 때만 열린다. 운영 코드(앱)에는 장애 주입 경로를 넣지 않는다.

## 4. 접근 방식

사용자가 세 가지를 골랐다(2026-12-23).

**4.1 외부 원천 데이터를 누가 만드나**

| 방식 | 동작 | 판단 |
|---|---|---|
| A. Mock이 전부 만든다 | 매입·지급·입금까지 Mock이 생성 | 배제. 결제사가 은행 입금까지 만드는 것은 실제 기관 경계와 다르고, 입금 불일치를 Mock 장애 주입으로 만들어야 해 Mock이 커진다 |
| B. 테스트가 전부 만든다 | Mock은 그대로, 테스트가 파일 작성 | 배제. 청구 전송을 받아 줄 상대가 없고, 승인 대사가 실제 외부 기록이 아닌 손으로 쓴 파일과의 비교가 된다 |
| **C. 섞는다 (채택)** | 청구 접수·거래 내역·매입 결과·지급 예정은 Mock, 은행 입금 파일만 테스트가 작성 | 결제사와 은행의 경계가 실제와 같다. 승인 대사가 Mock DB의 실제 기록과 맞춰져 2a의 "기록 유실" 건을 찾을 수 있다. 4a에 해당하는 것은 청구 접수·거래 내역·매입 결과다 |

**4.2 정정을 어디까지 하나**

| 방식 | 동작 | 판단 |
|---|---|---|
| **A. 드러내기까지만 (채택)** | 이월 두 건을 이슈로 잡고 결제·포인트 상태는 그대로 둔다 | T09~T11이 요구하는 것은 발견과 재현이다 |
| B. 결제 쪽 정정 포함 | 잘못 실패 처리된 승인에 운영자가 결제사 취소를 건다 | 이월. Phase 3의 "새 보상 시도를 만드는 운영 API"와 같은 기능이고 결제 상태 기계의 확장이다 |
| C. 포인트 정정까지 | B에 더해 이상 예약을 해제하는 조정 원장 | 이월. I-04와 I-06을 같이 다시 설계해야 한다 |

**4.3 Spring Batch 없이 작업을 어떻게 돌리나**

| 방식 | 동작 | 판단 |
|---|---|---|
| 1. 전부 멱등 재실행 | 모든 작업이 처음부터 다시 훑고 유일 키로 중복을 막는다 | 배제. 청구 응답 유실이 "보냈는지 모름"으로 구분되지 않는다 |
| 2. 전부 작업 행 선점 | `recovery_task`처럼 대상마다 작업 행과 lease | 배제. 파일 적재와 대사에는 과하고 테이블·상태가 크게 는다 |
| **3. 청구만 상태 행, 나머지는 1 (채택)** | `acquisition_request` 행이 전송 상태를 갖는다. 적재·대사는 유일 키로 멱등하게 다시 돈다. 실행 기록 한 종류로 동시 실행을 막는다 | PDF p.15의 구분과 같다. 단순함을 유지하면서 응답 유실만 따로 다룬다 |

## 5. 설계

### 5.1 전체 흐름

영업일 D가 끝난 뒤(D+1) 아래 순서로 실행한다. 모든 작업은 다시 실행해도 결과가 같다.

```
① SUBMIT_ACQUISITION(D, 결제사)   카드 원장 → 청구 생성 → Mock에 전송
② IMPORT_TRANSACTIONS(D, 결제사)  Mock 거래 내역 파일 D와 D−1 적재
③ IMPORT_ACQUISITIONS(D, 결제사)  Mock 매입 결과 파일 D와 D−1 적재
④ RECONCILE(D)                    승인 → 매입 → 내부 점검
   ...
⑤ RECONCILE(이후 영업일)          새로 들어온 원천과 열린 이슈를 다시 평가
```

순서를 어겨도 데이터가 망가지지는 않는다. 대기 이슈가 생겼다가 빠진 작업을 실행한 뒤의 대사에서 풀린다. ①이 이전 영업일의 미확정 청구를 다시 보내 접수시키면 그 결과는 D의 매입 결과 파일에 들어온다(5.3의 매입 영업일 규칙).

②·③은 D의 파일과 함께 D−1의 파일을 한 번 더 받는다. D의 파일은 받는 시점(D+1)에 아직 늘어날 수 있기 때문이다. timeout으로 `UNKNOWN`이 된 청구를 Mock이 파일을 내준 뒤에 접수하면 그 결과는 D의 파일에 뒤늦게 생긴다. 다음 날 실행이 D의 파일을 다시 받을 때는 D+1이 끝나 그 파일이 더 바뀌지 않으므로(5.3), 일별 순서만 지켜도 빠지는 결과가 없다. 이 결론은 접수가 그 영업일 파일의 마지막 수집 전에 커밋을 마친다는 전제 위에 있다. 자정에 걸친 접수(시각을 읽은 뒤 커밋 전에 다음 영업일이 되고 마지막 수집이 지나감)는 예외이며, 이때는 그 청구가 `NOT_ACQUIRED` `OPEN`으로 드러나고 그 영업일의 `IMPORT_ACQUISITIONS`를 다시 실행해 복구한다. 다시 받은 파일이 전과 같으면 해시가 같아 아무 일도 일어나지 않는다.

### 5.2 영업일

- 영업일은 `settlement.business-zone`(기본 `Asia/Seoul`) 기준 날짜다. 영업일 D의 구간은 `[D 00:00, D+1 00:00)`(한국 시간)이고 비교할 때 UTC 시각으로 바꾼다.
- Mock도 같은 규칙으로 파일을 자른다(`mockpg.business-zone`, 기본 `Asia/Seoul`). 두 설정이 다르거나 두 시계가 어긋나면 승인 대사에 거짓 누락이 생긴다. README에 전제로 적는다.
- 내부 원장 한 줄의 영업일은 `payment_entry.created_at`이 속한 날이다. 내부 확정 시각은 결제사 승인 시각보다 이를 수 없다(응답을 받은 뒤에 기록한다). 응답 유실 후 복구로 확정하면 하루 넘게 늦을 수도 있다. 그래서 승인 대사는 날짜가 아니라 키로 맞추고(5.7), 날짜는 "어느 영업일 실행에서 평가하나"에만 쓴다.
- "오늘"이 필요한 판정(기한 경과)은 앱 `Clock`의 현재 시각이 속한 영업일을 쓴다. 작업 인자의 영업일과 다르다.

### 5.3 Mock 결제사 (Mock V3)

기존 승인·취소 기록(`mock_authorization`, `mock_cancellation`)과 그 API 계약은 그대로 둔다. Mock의 테이블 구성은 빌더가 정하고, 아래 계약만 지킨다.

**청구 접수** `POST /v1/acquisitions`

요청: `requestId`, `kind`(`PURCHASE` | `REFUND`), `originalExtTxId`(원승인의 외부 거래 ID), `cancelExtTxId`(`REFUND`일 때 취소의 외부 거래 ID), `amount`, `merchantId`, `businessDate`.

| 조건 | 응답 |
|---|---|
| `PURCHASE`: 원승인이 APPROVED이고 금액이 같고 성공한 취소가 없고 다른 `requestId`로 매입되지 않음 | 200 `ACCEPTED` |
| `PURCHASE`: 원승인에 성공한 취소가 있음 | 200 `REJECTED`, `rejectCode=ALREADY_CANCELED` |
| `PURCHASE`: 원승인이 없음 / 금액이 다름 / 다른 `requestId`로 이미 매입됨 | 200 `REJECTED`, `ORIGINAL_NOT_FOUND` / `AMOUNT_MISMATCH` / `ALREADY_ACQUIRED` |
| `REFUND`: 원승인의 `PURCHASE`가 ACCEPTED이고, `cancelExtTxId`의 취소가 CANCELED이고 그 취소의 원승인이 `originalExtTxId`와 같고, 금액이 같고, 그 취소로 다른 `requestId`의 `REFUND`가 접수되지 않음 | 200 `ACCEPTED` |
| `REFUND`: 원승인의 매입이 없음 / 취소가 없거나 다른 원승인의 것 / 금액이 다름 / 이미 환불 매입됨 | 200 `REJECTED`, `PURCHASE_NOT_FOUND` / `CANCEL_NOT_FOUND` / `AMOUNT_MISMATCH` / `ALREADY_REFUNDED` |
| 같은 `requestId`, 같은 내용 | 처음과 같은 응답(멱등). 매입은 한 번만 기록된다 |
| 같은 `requestId`, 다른 내용 | 409 `REQUEST_ID_CONFLICT` |
| 형식 오류 | 400 |

- "다른 `requestId`로 매입되지 않음"과 "이미 환불 매입됨"은 동시 요청에서도 지켜져야 한다(원승인당 `PURCHASE` 하나, 취소당 `REFUND` 하나). 기존 `uk_mock_cancellation_canceled_original`과 같은 종류의 DB 제약으로 막는다.
- 접수된 청구의 매입 영업일은 "요청의 `businessDate`"와 "처음 접수한 시각의 Mock 영업일 − 1일" 중 늦은 날이다. 제때(D+1에) 보낸 D의 청구는 D의 매입이다. 하루 넘게 늦게 접수된 청구(D+2에 처음 접수된 D의 청구)는 D+1의 매입이 된다. 그래서 5.1의 일별 순서만 지켜도 늦게 접수된 청구의 결과가 그날 적재하는 파일에 들어오고, 앱에서는 매입 지연(`ACQUISITION_LATE`)으로 드러난다. 영업일 X의 매입 결과 파일은 X+1 영업일이 끝난 뒤에는 바뀌지 않는다(접수가 그 전에 커밋을 마친다는 전제다. 자정에 걸친 접수의 예외와 복구는 5.1). 같은 `requestId`의 재전송은 처음 정한 매입 영업일을 그대로 돌려준다. 4b는 이 규칙을 "지급 그룹이 닫힌 영업일" 기준으로 바꾼다.
- Mock은 요청의 `merchantId`를 검증하지 않고 그대로 기록한다. 앱은 항상 `settlement.merchant-id`를 보낸다. 4b의 지급 그룹이 이 값을 쓴다.

**파일 내보내기** `GET /v1/settlement-files/{type}?businessDate=YYYY-MM-DD`

`type`은 `transactions`, `acquisitions`다. 응답은 `text/csv`(UTF-8)이고 형식은 5.5다. 영업일 X의 파일은 X+1 영업일이 끝난 뒤에는 바뀌지 않는다. 매입 결과는 위 매입 영업일 규칙과 접수가 그 전에 커밋을 마친다는 전제 때문이고(자정에 걸친 접수의 예외와 복구는 5.1), 거래 내역은 판정 시각이 X인 기록이 X+1이 끝나기 전에 커밋을 마친다는 전제다. 해당 영업일에 행이 없어도 머리행과 꼬리행만 있는 파일을 준다. 요청한 영업일이 Mock 시계 기준으로 아직 끝나지 않았으면 409 `BUSINESS_DATE_NOT_ENDED`다. 4a의 파일 내보내기는 Mock의 상태를 바꾸지 않는다.

| 파일 | 행의 기준 | 필드 |
|---|---|---|
| `transactions` | 승인 판정 시각 또는 취소 확정 시각이 영업일에 속하는 APPROVED 승인·CANCELED 취소 | `kind`(`AUTH`/`CANCEL`), `extTxId`, `merchantRequestId`(취소는 취소 요청 ID), `originalExtTxId`(취소만), `amount`, `occurredAt` |
| `acquisitions` | 매입 영업일이 그날인 매입 결과 | `externalAcquisitionId`, `requestId`, `kind`, `amount`, `status`(`ACQUIRED`/`REJECTED`), `rejectCode`, `acquiredAt`, `acquisitionDate`(매입 영업일) |

**장애 주입(테스트 전용)** `/admin/acquisition-faults`

| 종류 | 효과 |
|---|---|
| `DELAY_RESPONSE` | 접수를 기록한 뒤 응답을 지연시킨다(응답 유실 재현). 기존 취소 장애 주입의 `DELAY_AFTER_SAVE`와 같은 방식이다 |
| `DROP` | 접수는 ACCEPTED로 응답하지만 매입 결과를 내지 않는다 |
| `REJECT` | 접수는 ACCEPTED, 매입 결과는 `status=REJECTED` |
| `DELAY` | 위 규칙으로 정한 매입 영업일을 N일 더 뒤로 한다 |

파일 내용을 바꾸는 장애(행 누락, 금액·ID 변조, 중복 행)는 Mock에 두지 않는다. 테스트가 Mock 파일을 내려받아 고친 뒤 업로드 API(5.9)로 올린다. Mock은 정직한 파일만 만든다.

`/admin/reset`은 매입 기록과 장애 주입도 비운다. `/admin/stats`에 접수 건수를 더한다(테스트가 "Mock 접수 1건"을 검증한다).

### 5.4 스키마 (V9)

PDF p.13의 테이블 중 4a가 쓰는 것은 `acquisition_request`, `acquisition_record`, `reconciliation_issue`다. `payout_record`, `deposit_record`는 4b, `settlement_run`/`item`은 4c다. PDF에 없는 테이블 세 개를 더한다. 이유는 표에 적는다.

| 테이블 | 주요 컬럼 | 유일 키 | 비고 |
|---|---|---|---|
| `acquisition_request` | `request_id`, `payment_entry_id`(FK), `kind`, `provider`, `merchant_id`, `amount`, `status`, `reject_code`, `business_date`, `submit_count`, `submitted_at`, `version`, `created_at`, `updated_at` | `request_id` / `payment_entry_id` | PDF p.13. `kind`·`reject_code`·`submit_count`는 추가 |
| `import_file` (추가) | `source_type`, `source`(결제사 ID), `business_date`, `content_hash`(SHA-256), `content`(원본), `row_count`, `status`, `reject_reason`, `imported_by`, `created_at`, `completed_at`, `reconciled_at` | (`source_type`, `source`, `business_date`, `content_hash`) | PDF p.15 "원본 파일과 내용 해시, 수집시각을 보존". `reconciled_at`은 대사 반영 여부(5.7) |
| `provider_transaction_record` (추가) | `provider`, `kind`, `ext_tx_id`, `merchant_request_id`, `original_ext_tx_id`, `amount`, `occurred_at`, `business_date`, `import_file_id`, `line_no` | (`provider`, `kind`, `ext_tx_id`) | 승인 대사의 외부 쪽. PDF는 대사 키만 정하고 테이블은 두지 않았다 |
| `acquisition_record` | `provider`, `external_acquisition_id`, `request_id`, `kind`, `amount`, `status`, `reject_code`, `acquired_at`, `business_date`(매입 영업일), `preceded_submission`, `import_file_id`, `line_no` | (`provider`, `external_acquisition_id`) | PDF p.13. `kind`와 `preceded_submission`은 추가 |
| `reconciliation_issue` | `stage`, `source_ref`, `issue_type`, `status`, `expected_amount`, `actual_amount`, `difference`(부호 있음), `provider`, `payment_id`, `business_date`, `detail`, `first_seen_at`, `last_seen_at`, `resolved_at`, `resolution_ref`, `version` | (`stage`, `source_ref`, `issue_type`) | PDF p.13. 금액·시각 컬럼은 PDF p.15 운영 화면 요구(예상액·실제액·차이·최종 조회 시점) |
| `settlement_job_run` (추가) | `job_type`, `business_date`, `scope`, `status`, `lease_until`, `triggered_by`, `reason`, `summary`, `started_at`, `finished_at` | 5.8의 배타 규칙 | 동시 실행 차단과 실행 이력 |

- 문자열 식별자 컬럼(`request_id`, `ext_tx_id`, `external_acquisition_id`, `source_ref` 등)은 기존 `merchant_request_id`처럼 `utf8mb4_0900_bin`으로 둔다. 대소문자만 다른 ID를 같은 행으로 보지 않게 한다.
- `amount`는 양수 CHECK.
- `acquisition_record.preceded_submission`은 그 결과를 삽입하는 순간에 정한다. 삽입 트랜잭션이 같은 `provider`·`request_id`의 청구 행을 잠그고 읽어, 청구가 없거나 `submit_count = 0`이면 참이다. 한 번 정하면 바꾸지 않는다. 청구 전송의 TX-A도 같은 행을 잠그므로 둘의 선후가 항상 정해진다. 시각을 비교하지 않으므로 시계가 같은 값을 돌려줘도 결과가 같다.
- `acquisition_request.updated_at`은 청구를 만들 때와 상태를 바꿀 때 기록한다. 대사가 "지난 대사 이후 상태가 바뀐 청구"를 고르는 근거다(5.7). `submitted_at`은 전송 시각이라 이 용도로 쓰지 않는다.
- 원천 레코드 2종은 적재 뒤 수정하지 않는다(갱신 메서드를 두지 않는다).
- `import_file.content`는 원본 바이트 그대로다(`LONGBLOB`). 크기 상한은 `settlement.import.max-file-bytes`(기본 20MB)이고 넘으면 400이다.

### 5.5 원천 파일 적재

**형식**: UTF-8 CSV, 줄바꿈 `\n`, 구분자 쉼표. 필드는 RFC 4180 규칙으로 인용한다(쉼표·큰따옴표·줄바꿈이 든 필드는 큰따옴표로 감싸고 안의 큰따옴표는 두 번 쓴다). 기존 Mock은 요청 ID에 이런 문자를 막지 않으므로 내보내기와 파서가 모두 이 규칙을 따라야 한다. 금액은 양의 정수, 시각은 UTC ISO-8601, 날짜는 `YYYY-MM-DD`.

```
HEADER,{type},{source},{businessDate}
{컬럼 이름 행}
{데이터 행} ...
TRAILER,{rowCount},{amountSum}
```

- `type`은 `TRANSACTIONS` | `ACQUISITIONS`, `source`는 결제사 ID다. 머리행에 영업일이 들어가므로 빈 파일도 날짜마다 해시가 다르다.
- 꼬리행의 `amountSum`은 그 파일의 `amount` 합계다.
- 4b가 종류(`PAYOUTS`, `DEPOSITS`)와 머리행 항목(최종본 표시)을 더한다. 4a의 파서는 머리행의 항목 수가 다르면 거부한다.

**들어오는 길 두 가지**: `IMPORT_*` 작업이 Mock에서 내려받는다. 작업 한 번이 영업일 D와 D−1의 두 파일을 받고(5.1), 하나라도 내려받지 못하면 작업은 `FAILED`다(받은 파일의 적재는 유효하다). 운영 API로 올릴 수도 있다(5.9). 두 길은 같은 검증·적재를 탄다.

**검증(적재 전)**: 머리행의 종류·출처·영업일이 요청과 같은지, 꼬리행의 행 수와 합계가 본문과 같은지, 모든 행이 형식에 맞는지, 모든 행이 그 파일의 영업일에 속하는지 본다. 매입 결과 행의 `acquisitionDate`는 머리행 영업일과 같아야 하고, 거래 내역 행의 `occurredAt`은 머리행 영업일의 구간(5.2) 안이어야 한다. 시각 필드(`occurredAt`, `acquiredAt`)는 UTC `Z` 표기이고 시는 00~23, 분·초는 00~59만 받는다(24:00:00과 윤초 표기 `:60`은 형식 오류다). 두 필드 모두 `1582-10-15T00:00:00Z`보다 이르면 저장할 때 값이 바뀌므로 거부하고, 저장 범위를 넘는 `+10000-01-01T00:00:00Z` 이상도 거부한다. 거부 사유는 `MALFORMED_ROW`다. 그래서 정상 파일에서는 같은 레코드가 영업일이 다른 두 파일에 들어갈 수 없다. 하나라도 어긋나면 파일 전체를 거부한다. `import_file`은 `REJECTED`와 사유로 남고 레코드는 0건이다. 잘린 다운로드가 일부만 적재되는 것을 막는다.

**적재**
0. 같은 (`source_type`, `source`)에 `LOADING`으로 남은 파일이 있으면, 영업일과 무관하게 오래된 것부터 저장해 둔 원본으로 먼저 끝낸다. 중단된 파일이 가진 레코드가 계속 가려지는 것을 막는다(아래 가시성 규칙). 먼저 끝내지 못하면 새 파일도 적재하지 않고 실패로 끝낸다.
1. 파일 해시로 `import_file`을 찾는다. `LOADED`면 아무것도 하지 않고 이전 결과를 돌려준다. `REJECTED`도 같다. 없으면 `LOADING`으로 만들고 원본을 저장한다.
2. 행을 `settlement.import.chunk-size`(기본 500)개씩 트랜잭션 하나로 넣는다. 행마다 유일 키로 기존 레코드를 찾는다.

| 기존 레코드 | 처리 |
|---|---|
| 없음 | 삽입 |
| 있음, 내용 같음 | 건너뜀(중복 행) |
| 있음, 내용 다름 | 건너뛰고 `SOURCE_CONFLICT` 이슈를 만든다. 기존 레코드는 그대로다 |

3. 모두 끝나면 `LOADED`로 바꾼다. 중간에 프로세스가 죽으면 `LOADING`으로 남고, 다시 적재하면 처음부터 다시 훑는다. 이미 들어간 행은 "내용 같음"으로 건너뛴다.

- "내용 같음"은 유일 키를 뺀 업무 필드가 모두 같은 것이다(`import_file_id`, `line_no`는 비교하지 않는다).
- 같은 출처·영업일에 해시가 다른 파일이 오면 새 `import_file`로 적재한다(정정 파일, 늦게 접수된 청구가 반영된 매입 결과 파일). 행 단위 규칙이 신규·중복·상충을 가른다.
- **대사가 읽는 레코드는 자신을 넣은 `import_file`이 `LOADED`인 것뿐이다.** `LOADING`으로 남은 파일의 레코드는 그 파일이 `LOADED`가 될 때까지 대사에 보이지 않는다.
- 가려진 레코드가 남지 않게 하는 장치가 둘이다. 같은 (`source_type`, `source`)의 적재는 영업일이 달라도 한 번에 하나만 돈다(5.8). 원천 유일 키의 범위가 이 범위 안이므로, 같은 레코드를 두 적재가 동시에 다루는 일이 없다. 그리고 0번 단계가 앞서 중단된 파일을 먼저 끝낸다. 그래서 어떤 파일이 `LOADED`가 되는 시점에는 같은 출처의 앞선 파일이 모두 `LOADED`이고, `LOADED`인 파일에 들어 있는 레코드는 항상 대사에 보인다.
- `SOURCE_CONFLICT`는 적재가 만든다. 이슈 하나가 상충한 행 하나다. `source_ref`는 `SRC:{sourceType}:{유일 키의 구성 요소들}:{상충한 파일의 import_file_id}:{line_no}`이고 `stage`는 파일 종류에 따른다(거래 내역은 승인, 매입 결과는 매입). `expected_amount`는 기존 레코드의 값, `actual_amount`는 그 행의 값이고 `detail`에 금액 외에 달랐던 필드를 적는다. 같은 키에 또 다른 값의 행이 오면 그 행의 이슈가 따로 생기므로, 한 이슈의 금액과 근거 파일·줄 번호는 항상 같은 행을 가리킨다. 같은 파일을 다시 적재해도 키가 같아 늘지 않는다. 대사가 다시 평가하지 않으며 4c의 수동 종결 전까지 `OPEN`이다.

### 5.6 매입 청구 (`SUBMIT_ACQUISITION`)

**청구 대상**: CARD Leg의 `payment_entry`(`attempt_id`가 있는 행). 승인 원장(`AUTHORIZE`)은 `PURCHASE`, 취소 원장(`CANCEL`)은 `REFUND`다. Phase 3의 보상 취소도 같은 카드 취소 원장이므로 같은 규칙을 따른다. POINT Leg의 원장은 청구하지 않는다. `request_id`는 원장 ID에서 파생한다(`ACQ-{payment_entry_id}`). 청구의 결제사는 그 원장의 시도가 간 결제사다.

**상태**

| 상태 | 의미 | 다음 |
|---|---|---|
| `CREATED` | 만들었고 응답을 확정한 적 없음. `submit_count = 0`이면 한 번도 보내지 않았다. 0보다 크면 보냈을 수 있다(전송 뒤 결과 반영 전에 중단) | 전송 대상 |
| `UNKNOWN` | 보냈는데 응답을 확정하지 못함(timeout, 5xx, `REQUEST_ID_CONFLICT`가 아닌 409, 형식이 다른 응답) | 같은 `request_id`로 재전송 대상 |
| `ACCEPTED` | Mock이 접수 | 최종 |
| `REJECTED` | Mock이 거절(`reject_code`) | 최종 |
| `NETTED` | 매입 전에 취소되어 보내지 않음 | 최종 |

**1단계: 청구 생성** (트랜잭션, 결제사별)

`created_at`이 영업일 D의 끝보다 앞이고 청구 행이 없는 카드 원장을 ID 순으로 읽는다. 조건이 "D에 속함"이 아니라 "D의 끝 이전이고 청구 없음"이므로 이전 실행이 놓친 원장(늦게 커밋된 행)도 다음 실행이 가져간다. 청구의 `business_date`는 D다.

| 원장 | 같은 Leg의 승인 청구 | 만드는 청구 |
|---|---|---|
| `AUTHORIZE`, 같은 Leg에 `CANCEL` 원장이 이미 있음 | (없음) | `PURCHASE` `NETTED` |
| `AUTHORIZE`, 그 외 | (없음) | `PURCHASE` `CREATED` |
| `CANCEL` | `NETTED`, 또는 `REJECTED` | `REFUND` `NETTED` |
| `CANCEL` | `ACCEPTED` | `REFUND` `CREATED` |
| `CANCEL` | `CREATED`, `UNKNOWN`, 또는 아직 없음 | 이번에는 만들지 않는다(승인 청구가 확정된 뒤 실행에서 정한다) |

같은 실행 안에서는 `AUTHORIZE` 원장을 먼저 처리한다. 승인 청구가 `ALREADY_CANCELED`가 아닌 사유로 `REJECTED`면 승인 쪽의 `ACQUISITION_REJECTED` 이슈가 드러내므로 `REFUND`는 보내지 않는다. `CANCEL` 원장인데 같은 Leg에 `AUTHORIZE` 원장이 없는 경우는 불변식 위반이다. 청구 생성이 예외로 실패한다.

**2단계: 전송** (청구 한 건씩)

대상은 그 결제사의 `business_date ≤ D`인 `CREATED`·`UNKNOWN` 청구 전부다. 이전 영업일에 확정하지 못한 청구도 함께 다시 보낸다.

1. TX-A: 청구 행을 잠그고 `CREATED`·`UNKNOWN`인지 확인한다. `PURCHASE`이고 `CREATED`이고 **`submit_count = 0`**이고 같은 Leg에 `CANCEL` 원장이 생겼으면 `NETTED`로 바꾸고 끝낸다. 아니면 `submit_count`와 `submitted_at`을 올리고 커밋한다.
2. 트랜잭션 밖에서 Mock에 보낸다.
3. TX-B: 청구 행을 잠그고, 상태가 아직 `CREATED`·`UNKNOWN`일 때만 반영한다. 200이고 본문이 `ACCEPTED`/`REJECTED` 계약에 맞으면 그 상태로 바꾼다. 409이고 JSON 본문의 `code`가 `REQUEST_ID_CONFLICT`면 `REJECTED`(reject_code `REQUEST_ID_CONFLICT`)로 확정한다. 앱은 한 청구의 내용을 바꾸지 않으므로 이 응답은 그 요청 ID를 다른 내용이 차지했다는 뜻이고, 다시 보내도 접수될 수 없다. `UNKNOWN`으로 두면 그 요청 ID의 매입 결과(다른 내용의 접수)가 정상 매입으로 인정될 수 있다(409 응답 자체가 유실되면 다음 전송까지는 이 위험이 남는다. 5.7의 한계). 그 밖의 응답은 `UNKNOWN`으로 바꾼다. 이미 최종 상태면 아무것도 바꾸지 않는다.

- `submit_count`가 0보다 큰 청구는 Mock이 접수했을 수 있으므로 `NETTED`로 바꾸지 않는다. 같은 `request_id`로 다시 보내 결과를 확인한 뒤 위 표대로 `REFUND`를 정한다. Mock이 `request_id`로 멱등이므로 매입은 한 번만 기록되고, 그래서 별도 조회 API가 없다.
- 전송 직전 취소와 겹치면 Mock이 `ALREADY_CANCELED`로 거절한다. 이 경우 `REFUND`는 `NETTED`가 되고 매입 대사는 이 쌍을 불일치로 보지 않는다(5.7).
- 청구 전송은 승인용 Circuit Breaker·Bulkhead를 거치지 않고 회로 집계에도 넣지 않는다. 전용 포트(`gateway.port`에 추가)와 HTTP 어댑터를 쓰고 timeout은 `settlement.gateway.*`로 따로 둔다. POST 자동 재전송은 없다.
- 실행 한 번은 대상 청구를 한 번씩만 보낸다. `UNKNOWN`이 남으면 실행 요약에 건수를 적고 작업은 성공으로 끝난다. 다음 실행이 다시 보낸다. 확정되지 않은 청구는 매입 결과가 없으면 매입 대사의 `NOT_ACQUIRED`가 기한 뒤 드러내고, 한 번이라도 전송한 청구에 매입 결과가 이미 와 있으면 접수된 것으로 보고 그대로 비교한다(5.7).

### 5.7 대사 (`RECONCILE`)

**평가 단위**: 대사는 "단위"를 평가한다. 단위를 평가한다는 것은 그 단위에 해당 단계의 표 전체를 다시 적용하는 것이다. 조건이 성립하는 유형은 이슈를 만들거나 갱신하고, 평가했는데 성립하지 않고 열린 이슈가 있으면 해소한다. 유형에 따라 다르게 다루지 않는다.

| 단계 | 단위 |
|---|---|
| 승인 | 키 하나: `provider` + 종류(승인/취소) + 요청 ID(승인은 `merchant_request_id`, 취소는 취소 요청 ID). Mock은 승인 요청 ID와 취소 요청 ID를 따로 관리하므로 두 ID가 같은 문자열일 수 있다. 종류가 다르면 다른 단위다 |
| 매입 | 카드 원장 한 줄(그 청구와 매입 결과들). 대응 청구가 없는 매입 결과는 그 결과 한 건 |
| 내부 점검 | 포인트 예약 하나 |
| 원천 도착 | 기대하는 파일 하나: 파일 종류 + 결제사 + 영업일 |

**평가 대상**: `RECONCILE(D)`는 아래 네 묶음의 단위를 평가한다.

1. 내부에서 온 것. 아래 원장 각각에 대해 매입 단위와 그 원장의 승인 키를 **둘 다** 평가한다.
   - 영업일 D의 카드 원장, 청구 영업일이 D인 청구의 원장.
   - 청구가 아직 없는 카드 원장 전부(`created_at`이 D의 끝 이전. 영업일과 무관).
   - 마지막으로 성공한 `RECONCILE`이 시작된 뒤 만들어지거나 상태가 바뀐 청구의 원장(`updated_at` 기준. 영업일과 무관).

   뒤의 두 줄이 있어서, D의 대사가 끝난 뒤에 커밋된 D의 원장(5.6의 "늦게 커밋된 행")도 다음 대사에서 승인 대사와 매입 대사를 모두 받는다. 청구가 없으면 둘째 줄이, 청구가 만들어진 뒤에는 셋째 줄이 잡는다.
2. 새로 들어온 원천: `LOADED`이고 `reconciled_at`이 비어 있는 모든 `import_file`의 행과 그 행이 가리키는 단위(매입 결과 → 청구의 원장, 거래 내역 → 승인 키). 영업일과 무관하다. 대사가 성공으로 끝나면 그 파일들의 `reconciled_at`을 채운다.
   - 파일이 도착했다는 사실 자체가 조건에 쓰이는 판정(`EXTERNAL_MISSING`의 WAITING → OPEN, `SOURCE_FILE_MISSING`)은 이 묶음이 아니라 3번이 맡는다. 그런 단위에는 이미 열린 `WAITING` 이슈가 있기 때문이다. 카드 원장은 커밋된 뒤 첫 대사에서 반드시 평가되고(1번), 그때 외부 기록이 없으면 `EXTERNAL_MISSING`이 열린다.
3. 열린 이슈: `WAITING`·`OPEN` 이슈가 속한 단위 전부. 영업일과 무관하다. `SOURCE_CONFLICT`는 뺀다.
4. 기대하는 파일: 설정된 결제사(`payment.gateway.providers`)마다 영업일 D의 거래 내역 파일과 매입 결과 파일.

2번이 있어서, 이미 정상으로 판정된 단위에 나중에 원천이 더 오는 경우(정상 매입 뒤의 중복 매입 결과)도 다시 평가된다.

**이슈의 수명**

| 상태 | 의미 |
|---|---|
| `WAITING` | 아직 불일치가 아니다. 기한이 지나지 않았다. 모든 대기에는 기한이 있다 |
| `OPEN` | 불일치다 |
| `RESOLVED` | 다시 평가했더니 조건이 사라졌다. `resolved_at`과 `resolution_ref`(해소 근거 레코드)를 남긴다 |

- 이슈는 (`stage`, `source_ref`, `issue_type`)로 하나다. 다시 발견되면 `last_seen_at`, 금액, `detail`을 그때의 근거로 갱신하고 `first_seen_at`은 그대로 둔다. 조회 응답의 최종 확인 시각과 근거가 같은 시점을 가리킨다.
- `source_ref`는 구성 요소를 `:`로 잇는다. 요소 안의 `%`와 `:`는 `%25`, `%3A`로 바꿔 쓴다. 외부 ID에 `:`가 들어 있어도 서로 다른 키가 같은 문자열이 되지 않는다.
- `WAITING` → `OPEN`은 같은 행의 상태 변경이다. `RESOLVED`된 이슈의 조건이 다시 생기면 같은 행을 `OPEN`(또는 `WAITING`)으로 되돌리고 `resolved_at`·`resolution_ref`를 비운다.
- 4a에서 이슈를 해소하거나 되돌리는 것은 대사뿐이다. 이슈를 만드는 것은 대사와 적재(`SOURCE_CONFLICT`)다.
- 유형마다 **처리 구분**이 하나 있다(같은 유형이 표의 여러 행에 나와도 구분은 같다). `AUTO`는 원천이 더 오거나 내부 상태가 확정되면 풀리는 것이 보통인 유형이고, `MANUAL`은 원천 레코드가 불변이라 기다려도 풀리지 않는 것이 보통인 유형이다. 운영자가 무엇을 기다리고 무엇을 조사할지 가르는 정보일 뿐이다(PDF p.15 "자동 복구 대상과 수동 조사 대상을 구분"). 상태 전이에는 영향을 주지 않는다. `MANUAL` 유형도 재평가에서 조건이 성립하지 않으면 RESOLVED다.
- **평가하지 않은 것은 해소가 아니다.** 표에서 "비교하지 않는다"로 건너뛴 유형의 열린 이슈는 그대로 둔다. 건너뛰는 것은 일대일 대응이 있어야 할 수 있는 금액·ID 비교뿐이다. 매입 대사에서 확정된 청구(`NETTED`·`REJECTED`)에 결과가 있을 때의 `ACQUISITION_REJECTED`·`DUPLICATE_ACQUISITION`도 건너뛴다(그 행은 존재 여부 판정인 `NOT_ACQUIRED`와 `UNEXPECTED_ACQUISITION`만 평가한다). 존재 여부와 기한을 보는 유형(`WAITING`이 될 수 있는 유형)은 건너뛰지 않고 항상 평가한다. 그래서 건너뛰기 때문에 대기가 기한 없이 남는 일은 없다.
- 한 단위에 여러 행의 조건이 동시에 성립할 수 있다(예: 금액 차이와 지연). 성립하는 유형마다 이슈가 하나씩 생긴다.
- 대기 기한의 공통 설정은 `settlement.pending-due-days`(기본 1)다. "기준 영업일 + N일"을 오늘이 넘으면 기한 경과다.

**승인 대사** (`stage = AUTHORIZATION`) — `source_ref`는 `AUTH:{provider}:{merchantRequestId}` 또는 `CANCEL:{provider}:{cancelRequestId}`.

| 외부 기록(`provider`·`kind`·요청 ID가 같은 `provider_transaction_record`) | 내부(같은 결제사·같은 종류의 시도) | 이슈 | 상태 | 구분 |
|---|---|---|---|---|
| 외부 거래 ID가 다른 행이 둘 이상 | (무관) | `DUPLICATE_EXTERNAL`. 금액·외부 ID 비교(`AMOUNT_MISMATCH`, `EXTERNAL_ID_MISMATCH`)만 하지 않는다. 아래의 존재 여부 판정(`INTERNAL_MISSING`, `EXTERNAL_MISSING`)은 "외부 기록 있음"으로 그대로 평가한다 | OPEN | MANUAL |
| 하나 | SUCCEEDED 시도와 원장, 금액·외부 거래 ID 같음(취소는 `original_ext_tx_id`가 내부 원승인의 외부 거래 ID와도 같음) | 없음 | | |
| 하나 | SUCCEEDED 시도와 원장, 금액 다름 | `AMOUNT_MISMATCH` | OPEN | MANUAL |
| 하나 | SUCCEEDED 시도와 원장, 외부 거래 ID 또는 취소의 원승인 ID가 다름 | `EXTERNAL_ID_MISMATCH` | OPEN | MANUAL |
| 하나 이상 | 시도가 `SENDING`·`UNKNOWN`, 오늘 ≤ 외부 거래 영업일 + `pending-due-days` | `INTERNAL_MISSING` | WAITING | AUTO |
| 하나 이상 | 시도가 `SENDING`·`UNKNOWN`, 기한 경과 | `INTERNAL_MISSING` | OPEN | AUTO |
| 하나 이상 | 시도가 `REJECTED`·`NOT_SENT`, 또는 시도가 없음 | `INTERNAL_MISSING` | OPEN | AUTO |
| 없음 | 카드 원장 있음. 외부 기록이 있을 수 있는 영업일(아래)의 거래 내역 파일 중 `LOADED`가 아닌 것이 있고 오늘 ≤ 원장 영업일 + `pending-due-days` | `EXTERNAL_MISSING` | WAITING | AUTO |
| 없음 | 카드 원장 있음. 그 영업일들의 파일이 모두 `LOADED`이거나 기한 경과 | `EXTERNAL_MISSING` | OPEN | AUTO |

- 외부 기록이 둘 이상이면 `INTERNAL_MISSING`의 기한은 그중 가장 이른 외부 거래 영업일로 잰다. 나중에 온 중복 기록이 이미 흐르던 기한을 늦추지 않는다.
- 외부 기록은 영업일로 자르지 않고 적재된 전체에서 키로 찾는다.
- **외부 기록이 있을 수 있는 영업일**은 그 원장의 시도가 만들어진 영업일(`payment_attempt.created_at`)부터 원장의 영업일(`payment_entry.created_at`)까지다. 결제사는 시도를 보낸 뒤에, 그리고 내부가 확정하기 전에 판정하기 때문이다. 대부분은 하루이고, 응답 유실 뒤 복구로 확정한 거래는 여러 날일 수 있다. 이 범위의 파일이 다 오기 전에는 누락을 확정하지 않는다. 기한이 지나면 파일이 없어도 OPEN이 되고, 빠졌던 파일을 적재한 뒤의 대사에서 RESOLVED다.
- `INTERNAL_MISSING` OPEN이 2a·2b에서 이월한 "결제사 기록 유실로 실패 처리된 실제 승인"이다. `payment_id`와 `detail`(시도 상태)에 근거를 남긴다. 시도가 나중에 SUCCEEDED로 확정되면 RESOLVED다.
- 복구 작업이 격리(PARKED)되면 시도는 `UNKNOWN`으로 계속 남는다. 이 건은 기한 뒤 OPEN이 되어 묻히지 않는다.

**매입 대사** (`stage = ACQUISITION`) — `source_ref`는 `ENTRY:{paymentEntryId}`, 대응 청구가 없는 매입 결과는 `ACQREC:{provider}:{externalAcquisitionId}`.

매입 결과는 `provider`와 `request_id`가 둘 다 청구와 같은 `acquisition_record`다. 매입 기한은 원장의 영업일 + `settlement.acquisition-due-days`(기본 1)다. 지연도 원장의 영업일을 기준으로 본다. 청구 영업일은 청구 전송 작업을 거른 날만큼 함께 밀려서, 그것을 기준으로 삼으면 늦은 매입이 숨는다. 금액·종류·지연 비교는 `ACQUIRED` 결과 중 먼저 적재된 한 건으로 한다.

**전송된 청구**는 `ACCEPTED`, `UNKNOWN`, 그리고 `submit_count > 0`인 `CREATED`다. **전송되지 않은 청구**는 `submit_count = 0`인 `CREATED`다(만들기만 하고 한 번도 보내지 않았다).

**전송보다 먼저 온 결과**는 `preceded_submission`이 참인 매입 결과다(5.4). 적재할 때 한 번 정해져 바뀌지 않으므로 이 판정은 대사를 언제 돌리든 같다.

| 청구 | 매입 결과 | 이슈 | 상태 | 구분 |
|---|---|---|---|---|
| `NETTED` | 없음 | 없음 | | |
| `PURCHASE` `REJECTED`(`ALREADY_CANCELED`), 같은 Leg에 `CANCEL` 원장 있음 | 없음 | 없음(매입 전 취소) | | |
| `REJECTED`(그 외. `ALREADY_CANCELED`인데 `CANCEL` 원장이 없는 경우 포함) | 없음 | `ACQUISITION_REJECTED` | OPEN | MANUAL |
| `NETTED`, `REJECTED` | 어떤 결과든 있음 | `UNEXPECTED_ACQUISITION`. 아래 비교는 하지 않는다 | OPEN | MANUAL |
| 어떤 상태든 | 전송보다 먼저 온 결과가 있음 | `UNEXPECTED_ACQUISITION`. 그 결과는 아래 비교에 쓰지 않는다 | OPEN | MANUAL |
| 없음, 전송되지 않은 청구, 전송된 청구 | 결과가 하나도 없음(전송보다 먼저 온 결과는 세지 않는다), 오늘 ≤ 매입 기한 | `NOT_ACQUIRED` | WAITING | AUTO |
| 위와 같음 | 결과가 하나도 없음, 기한 경과 | `NOT_ACQUIRED` | OPEN | AUTO |
| 전송된 청구 | `REJECTED` 결과가 하나라도 있음(`ACQUIRED`와 섞여 있어도) | `ACQUISITION_REJECTED` | OPEN | MANUAL |
| 전송된 청구 | 결과가 둘 이상(외부 매입 ID가 다름. 상태가 같든 다르든) | `DUPLICATE_ACQUISITION` | OPEN | MANUAL |
| 전송된 청구 | `ACQUIRED`, `kind`가 청구와 다름 | `ACQUISITION_KIND_MISMATCH`. 금액·지연은 비교하지 않는다 | OPEN | MANUAL |
| 전송된 청구 | `ACQUIRED`, 금액이 청구와 다름 | `ACQUISITION_AMOUNT_MISMATCH` | OPEN | MANUAL |
| 전송된 청구 | `ACQUIRED`, 매입 영업일이 원장 영업일보다 늦음 | `ACQUISITION_LATE` | OPEN | MANUAL |
| (대응 청구 없음: `provider`+`request_id`가 같은 청구가 없다) | 어떤 결과든 | `UNEXPECTED_ACQUISITION` | OPEN | MANUAL |

- 전송된 청구에 결제사와 요청 ID가 같은 매입 결과가 있으면 결제사가 그 청구를 접수한 것으로 본다. 청구가 아직 `UNKNOWN`이거나 `submit_count > 0`인 `CREATED`여도(응답 유실 뒤 재전송 전) `ACCEPTED`와 똑같이 비교한다. 청구 상태는 다음 `SUBMIT_ACQUISITION`이 확정한다.
- 위 판단의 한계: 매입 결과 파일에는 원승인 ID가 없어 결과를 청구 내용과 묶을 수 없다. 그래서 다른 쪽이 같은 요청 ID로 접수한 매입의 결과는, 앱의 청구가 `UNKNOWN`인 동안(충돌 응답이 유실된 경우) 종류·금액·영업일이 같으면 그 청구의 결과로 인정된다. 다음 전송이 409를 받아 `REJECTED`가 되면 그 뒤의 대사에서 `UNEXPECTED_ACQUISITION`으로 드러난다. 결과와 청구 내용을 묶는 것은 4b가 매입 결과 파일을 다시 열 때 다룬다.
- 전송보다 먼저 온 결과는 앱이 보내기 전에 생긴 매입이다. 응답 유실로 설명할 수 없으므로 `UNEXPECTED_ACQUISITION`이다. 나중에 그 청구가 전송되어 `ACCEPTED`가 돼도 이 결과는 여전히 "먼저 온 결과"이므로 이슈는 OPEN으로 남고, 정상 비교는 전송 뒤에 적재된 결과로만 한다. 중간에 대사를 돌렸는지와 무관하다.
- 청구 행이 생기기 전에 적재된 결과는 `ACQREC:` 단위의 `UNEXPECTED_ACQUISITION`이다. 나중에 그 `request_id`의 청구가 만들어지면 `ACQREC:` 이슈는 RESOLVED되고(대응 청구가 생겼다), 같은 결과가 `ENTRY:` 단위에서 "전송보다 먼저 온 결과"로 다시 잡힌다.
- 한 청구에 `ACQUIRED`와 `REJECTED`가 함께 오면 Mock 계약에 없는 상태다. `ACQUISITION_REJECTED`와 `DUPLICATE_ACQUISITION`이 둘 다 열린다. `REJECTED`가 먼저 와서 `ACQUISITION_REJECTED`가 열린 뒤 `ACQUIRED`가 더 와도 `ACQUISITION_REJECTED`는 해소되지 않는다(`REJECTED` 결과가 여전히 있다).
- PDF p.14의 분류와의 대응: 미매입 = `NOT_ACQUIRED`, 거절 = `ACQUISITION_REJECTED`, 지연 = `ACQUISITION_LATE`, 중복 매입 = `DUPLICATE_ACQUISITION`.
- `NOT_ACQUIRED`는 늦게라도 `ACQUIRED` 결과가 오면 RESOLVED이고, 그때 `ACQUISITION_LATE`가 따로 생긴다.
- 다른 결제사 파일에 같은 `request_id`가 들어 있으면 대응 청구가 없는 결과로 본다.
- 4a의 순매입액은 "`ACQUIRED` 결과가 있는 `PURCHASE` 청구 금액의 합 − `ACQUIRED` 결과가 있는 `REFUND` 청구 금액의 합"으로 확인만 한다(S-1). `NETTED` 청구는 양쪽 모두에 들어가지 않는다. 지급 그룹 단위의 순매입액과 수수료는 4b다.

**원천 도착** — `source_ref`는 `FILE:{sourceType}:{provider}:{businessDate}`, `stage`는 파일 종류에 따른다(거래 내역은 승인, 매입 결과는 매입).

| 조건 | 이슈 | 상태 | 구분 |
|---|---|---|---|
| 그 결제사·영업일·종류의 `LOADED` 파일이 하나도 없음, 오늘 ≤ 영업일 + `pending-due-days` | `SOURCE_FILE_MISSING` | WAITING | AUTO |
| 위와 같고 기한 경과 | `SOURCE_FILE_MISSING` | OPEN | AUTO |

- 행이 없는 빈 파일도 `LOADED`면 도착한 것이다. 거래가 없던 날과 파일이 오지 않은 날을 이것으로 가른다.
- 내부 원장도 외부 기록도 없어 다른 단위가 하나도 만들어지지 않는 경우(결제사에는 승인이 있는데 내부는 실패로 확정했고 거래 내역 파일도 오지 않은 날)에도 이 이슈가 남는다. 파일이 적재되면 RESOLVED되고, 그 파일의 행이 `INTERNAL_MISSING`을 드러낸다.
- 이 판정은 `RECONCILE(D)`가 실행된 영업일에 대해서만 생긴다. 영업일마다 대사를 실행하는 것은 운영 절차이고(README), 4c의 마감이 그 영업일의 대사 성공을 선행 조건으로 삼는다.

**내부 점검** (`stage = INTERNAL`)

| 조건 | 이슈 | `source_ref` | 상태 | 구분 |
|---|---|---|---|---|
| POINT Leg가 FAILED인데 그 결제의 예약이 HELD(Phase 3 설계 5.4의 이상 예약) | `ORPHAN_POINT_RESERVATION` | `RESERVATION:{reservationId}` | OPEN | MANUAL |

영업일과 무관하게 현재 상태 전체를 본다. 예약이 HELD가 아니게 되면 RESOLVED다. 식별 조건은 README "포인트 이상 예약 대조"의 SQL과 같아야 한다.

### 5.8 실행 기록과 재실행

- 작업 종류: `SUBMIT_ACQUISITION`, `IMPORT_TRANSACTIONS`, `IMPORT_ACQUISITIONS`, `RECONCILE`. `scope`는 결제사 ID 또는 `*`(대사)다. 업로드로 들어온 적재도 같은 종류로 기록한다.
- 실행마다 `settlement_job_run` 행 하나를 만든다. 지켜야 할 것은 다섯 가지다.
  1. **같은 작업의 배타**: `IMPORT_*`와 `SUBMIT_ACQUISITION`은 영업일과 무관하게 같은 (`job_type`, `scope`)가 동시에 하나만 `RUNNING`이다. 적재는 원천 유일 키에 영업일이 없어 다른 영업일 파일이 같은 레코드를 다룰 수 있고, 청구는 이전 영업일 것도 다시 보내기 때문이다.
  2. **대사의 배타**: `RECONCILE`은 다른 어떤 정산 작업과도 동시에 돌지 않는다. `RECONCILE`이 `RUNNING`이면 다른 작업은 시작하지 못하고, 다른 작업이 `RUNNING`이면 `RECONCILE`은 시작하지 못한다. 대사가 읽는 동안 원천이 바뀌지 않게 한다.
  3. 배타에 걸린 요청은 409 `SETTLEMENT_JOB_RUNNING`이다.
  4. **중단된 실행**: 프로세스가 죽어 `RUNNING`으로 남은 실행은 `lease_until`(시작 시 현재 + `settlement.job.lease`, 기본 10분, 청크·건마다 연장)이 지나면 새 실행이 `ABANDONED`로 바꾸고 시작할 수 있다.
  5. **뒤늦게 돌아온 실행**: 실행의 모든 쓰기 트랜잭션은 그 안에서 자기 실행 행을 잠그고 아직 `RUNNING`이며 자기 것인지 확인한 뒤에 쓴다. 확인과 쓰기가 같은 트랜잭션이므로 사이에 끼어들 수 없다. 아니면 쓰지 않고 멈춘다. 청구 결과 반영, 레코드 삽입, 이슈 생성·갱신·해소, `reconciled_at` 기록, 실행 종료 처리가 모두 해당한다. `ABANDONED`로 바꾸는 쪽도 같은 행을 잠그므로 둘이 직렬화된다(기존 `RecoveryGuard`의 lease 소유 확인과 같은 원칙).
- 끝난 실행(`SUCCEEDED`, `FAILED`, `ABANDONED`)은 지우지 않는다. 실행자, 사유, 시작·종료 시각, 요약(처리·건너뜀·상충·미확정 건수)이 남는다.
- 구현 방법(생성 컬럼 유일 키, 행 잠금, 전용 잠금 행 등)은 빌더가 정한다. Mock의 `uk_mock_cancellation_canceled_original`과 V5의 `active_marker`가 같은 종류의 선례다.
- 재실행의 근거는 실행 기록이 아니라 데이터의 유일 키다. 실행 기록이 `FAILED`·`ABANDONED`여도 이미 커밋된 청구·레코드·이슈는 유효하고, 다시 실행하면 남은 것만 처리된다. 대사가 중간에 실패하면 `reconciled_at`은 채워지지 않아 다음 대사가 같은 파일을 다시 본다.

### 5.9 운영 API

모두 `/v1/ops/settlement` 아래이고 기존 운영 인증을 쓴다.

| 메서드·경로 | 동작 | 응답 |
|---|---|---|
| `POST /jobs` | 본문 `jobType`, `businessDate`, `provider`(대사는 생략), `reason`. 동기로 실행한다 | 200 실행 요약 / 400 형식 오류 / 409 `SETTLEMENT_JOB_RUNNING` / 502 `SETTLEMENT_SOURCE_UNAVAILABLE` |
| `POST /source-files?type=&source=&businessDate=&reason=` | 본문이 CSV. 두 종류 모두 받는다. 해당 `IMPORT_*` 작업으로 기록된다 | 200 적재 요약(신규·중복·상충 건수) / 400 파일 거부(사유 포함) / 409 |
| `GET /job-runs` | `jobType`, `businessDate`, `status`, 페이지 | 200 목록 |
| `GET /issues` | `stage`, `issueType`, `status`, `handling`, `provider`, `businessDate` 범위, 페이지 | 200 목록 |
| `GET /issues/{id}` | 이슈 ID, 결제 ID, 단계, 유형, `sourceRef`, 처리 구분(`AUTO`/`MANUAL`), 예상액, 실제액, 차이, 상태, 최초·최종 확인 시각, 해소 근거, `detail` | 200 / 404 |

- `reason`은 필수(1~200자)이고 `settlement_job_run`에 남는다. 실행자는 `X-Operator-Id`다.
- 영업일이 오늘 이후면 400이다. `SUBMIT_ACQUISITION`과 파일 적재(내려받기·업로드 모두)는 오늘 영업일도 400이다(영업일이 끝나야 한다). `RECONCILE`은 오늘도 받는다.
- 결제사 파일을 내려받다가 실패하면(연결 실패, timeout, 4xx, 5xx) 작업은 `FAILED`이고 `import_file`은 만들지 않는다. 응답은 502 `SETTLEMENT_SOURCE_UNAVAILABLE`이다.
- 결제 ID가 없는 이슈(`UNEXPECTED_ACQUISITION`, 내부 시도가 없는 `INTERNAL_MISSING` 등)는 `sourceRef`로 원천을 찾는다.
- 동기 실행이므로 입력이 크면 응답이 늦다. 4a의 한계로 문서에 적고, 비동기 실행은 4c의 스케줄 실행과 함께 본다.

### 5.10 설정

| 키 | 기본 | 뜻 |
|---|---|---|
| `settlement.business-zone` | `Asia/Seoul` | 영업일 시간대 |
| `settlement.merchant-id` | `M001` | 단일 가맹점 ID |
| `settlement.acquisition-due-days` | `1` | 매입 기한(원장 영업일 + N일) |
| `settlement.pending-due-days` | `1` | 내부 미확정, 원천 파일 미도착의 대기 기한 |
| `settlement.import.chunk-size` | `500` | 적재 트랜잭션당 행 수 |
| `settlement.import.max-file-bytes` | `20MB` | 파일 크기 상한 |
| `settlement.job.lease` | `10m` | 실행 lease |
| `settlement.gateway.connect-timeout` / `read-timeout` | 승인용과 같은 값 | 청구 전송·파일 내려받기 |

잘못된 값(음수, 0 이하의 청크 크기 등)은 기동 실패다(기존 설정 검증과 같은 방식).

## 6. 검증 시나리오

인수 테스트는 실제 MySQL과 Mock A·B 컨테이너로 돈다. 영업일 D는 테스트 시각 기준으로 정하고, 앱과 Mock의 시계를 함께 옮긴다. "변조 업로드"는 테스트가 Mock 파일을 내려받아 행과 꼬리행을 고친 뒤 `POST /source-files`로 올리는 것이다.

**T09(승인·매입 부분)와 PDF 예시**

| ID | Given / When | Then |
|---|---|---|
| S-1 | 영업일 D에 A사 카드 결제 100,000 + 110,000 + 30,000(240,000원), 30,000원 건은 D에 취소. D+1에 ①~④ | 청구 `PURCHASE` ACCEPTED 2건, 30,000원 쌍은 `NETTED`. 매입 결과 `ACQUIRED` 2건, 순매입 210,000원. 이슈 0건 |
| T09-c | S-1에서 110,000원 청구에 Mock `DROP` 주입 | D+1 대사: `NOT_ACQUIRED` WAITING. D+2 대사: OPEN(같은 행, `first_seen_at` 유지) |
| T09-d | 매입 결과 파일에 같은 `requestId`의 행을 외부 매입 ID만 바꿔 하나 더 넣어 변조 업로드 | `DUPLICATE_ACQUISITION` OPEN, 다른 이슈 없음 |
| T09-e | 거래 내역 파일에서 승인 한 행을 빼고 변조 업로드 | `EXTERNAL_MISSING` OPEN 1건, 다른 이슈 없음 |

T09의 입금 부분(100원 차이, 예정일 이전 대기)은 4b에서 검증한다.

**승인 대사**

| ID | Given / When | Then |
|---|---|---|
| A-1 | Mock에 승인이 있고 내부 시도는 `NOT_SENT`로 확정(2a의 기록 유실 상황: 조회 시점에 Mock 기록을 지웠다가 되돌림) | `INTERNAL_MISSING` OPEN, `payment_id` 있음. 결제·시도·원장 행 변화 없음 |
| A-2 | 승인 응답 유실로 시도 UNKNOWN인 채 대사 → 복구로 PAID → 다시 대사 | `INTERNAL_MISSING` WAITING → RESOLVED |
| A-2' | A-2에서 복구 없이 기한(외부 거래 영업일 + 1)을 넘겨 대사 | `INTERNAL_MISSING` OPEN |
| A-3 | 내부에 없는 승인을 테스트가 Mock에 직접 생성 | `INTERNAL_MISSING` OPEN, `payment_id` 없음 |
| A-4 | 거래 내역 변조: 금액 변경 / 같은 요청 ID에 외부 거래 ID가 다른 행 추가 / 외부 거래 ID만 변경 / 취소 행의 `originalExtTxId` 변경 | `AMOUNT_MISMATCH`(차이 금액) / `DUPLICATE_EXTERNAL` / `EXTERNAL_ID_MISMATCH` / `EXTERNAL_ID_MISMATCH` |
| A-4' | 같은 문자열을 승인 요청 ID와 취소 요청 ID로 쓴 두 거래 | 서로 다른 단위로 평가되고 `DUPLICATE_EXTERNAL` 없음 |
| A-4'' | `AMOUNT_MISMATCH`가 열린 키에 외부 거래 ID가 다른 행이 더 적재됨 | `DUPLICATE_EXTERNAL` OPEN, `AMOUNT_MISMATCH`는 OPEN 그대로(평가하지 않은 것은 해소가 아니다) |
| A-4''' | `EXTERNAL_MISSING`이 WAITING인 키에 외부 거래 ID가 다른 두 행이 적재됨 | `DUPLICATE_EXTERNAL` OPEN, `EXTERNAL_MISSING` RESOLVED(외부 기록이 있다). 대기가 남지 않는다 |
| A-4'''' | 내부 시도 UNKNOWN. 같은 승인 요청 ID로 D와 D+1에 외부 거래 ID가 다른 두 행. D+2에 대사 | `DUPLICATE_EXTERNAL` OPEN, `INTERNAL_MISSING`은 D 기준으로 기한이 지나 OPEN(D+1 기준의 WAITING이 아니다) |
| A-5 | 거래 내역 파일 적재 전에 대사 → 적재 후 대사 | `EXTERNAL_MISSING` WAITING → RESOLVED |
| A-5' | 거래 내역 파일을 끝내 적재하지 않고 기한을 넘겨 대사 | `EXTERNAL_MISSING` OPEN |
| A-5'' | 거래 내역 파일 없이 D+1에 `RECONCILE(D)`(`EXTERNAL_MISSING` WAITING) → 기한 전에 승인 한 행이 빠진 파일을 변조 업로드한 경우와 빈 파일을 올린 경우 → 대사 | 기한 전이어도 빠진 건의 `EXTERNAL_MISSING`이 OPEN(파일이 다 왔는데 없다). 파일에 있는 건은 RESOLVED |
| A-5''' | D의 카드 원장 E가 `RECONCILE(D)` 성공 뒤에 커밋됨(테스트가 `created_at`이 D인 원장을 대사 뒤에 넣는다). 거래 내역 파일 D에는 E가 없다. 이어서 (가) 바로 `RECONCILE(D+1)` (나) `SUBMIT_ACQUISITION(D+1)` 뒤 `RECONCILE(D+1)` | 두 경우 모두 E의 승인 키가 평가되어 `EXTERNAL_MISSING` OPEN |
| A-6 | 23:59(한국 시간)에 Mock 승인, 응답 유실 후 다음 날 00:01에 복구로 확정 | 외부는 파일 D, 내부 원장은 D+1. 두 영업일 대사 뒤 이슈 0건 |
| A-6' | A-6에서 D의 거래 내역 파일 없이 D+1의 빈 파일만 적재하고 D+2에 대사 → D 파일 적재 뒤 대사 / D 파일 없이 기한을 넘겨 대사 | 첫 대사: `EXTERNAL_MISSING` WAITING(시도가 만들어진 D의 파일이 아직 없다). 적재 뒤 RESOLVED / 기한 경과 뒤 OPEN |
| A-2'' | 시도 UNKNOWN으로 `INTERNAL_MISSING` WAITING → 복구가 `NOT_SENT`로 확정 → 대사 | 같은 행이 OPEN, `detail`의 시도 상태가 `NOT_SENT`로 갱신된다 |
| A-7 | 취소 원장도 같은 규칙: 취소 행을 뺀 변조 업로드 | `EXTERNAL_MISSING`(`CANCEL:` 참조) |

**청구**

| ID | Given / When | Then |
|---|---|---|
| Q-1 | D에 승인, D+1에 취소. D의 청구는 D+1 취소 전에 전송 | `PURCHASE` ACCEPTED(D), D+1 실행에서 `REFUND` ACCEPTED(D+1). 매입 결과도 각각 `ACQUIRED` |
| Q-2 | 청구 응답 유실(`DELAY_RESPONSE`) → 재실행 | 첫 실행 뒤 `UNKNOWN`, 재실행 뒤 `ACCEPTED`. Mock 접수 1건, `submit_count` 2 |
| Q-2' | Q-2에서 재실행 전에(청구 `UNKNOWN`) 매입 결과를 적재하고 대사 → 재실행으로 `ACCEPTED` → 다시 대사 | 두 대사 모두 매입 결과가 정상 비교되고 이슈 0건. `NOT_ACQUIRED` 없음 |
| Q-3 | TX-A 커밋 뒤 전송 전에 중단(테스트가 전송 단계를 실패시킴) → 재실행 | `ACCEPTED`, Mock 접수 1건 |
| Q-4 | `PURCHASE`가 `CREATED`·`submit_count = 0`인 상태에서 결제 취소 → 전송 실행 | 보내지 않고 `NETTED`. 이후 `REFUND`도 `NETTED`. Mock 접수 0건, 이슈 0건 |
| Q-5 | `PURCHASE`가 `UNKNOWN`(Mock은 접수함)인 상태에서 결제 취소 → 재실행 | `PURCHASE` ACCEPTED 확인 뒤 다음 실행에서 `REFUND` CREATED → ACCEPTED |
| Q-5' | 전송은 Mock에 도착했고 TX-B 전에 중단(`CREATED`, `submit_count = 1`) → 결제 취소 → 재실행 | `NETTED`가 되지 않는다. 재전송으로 `ACCEPTED` 확인, 다음 실행에서 `REFUND` ACCEPTED. Mock 매입 1건·환불 1건 |
| Q-6 | Mock에서 취소가 먼저 확정된 뒤 `PURCHASE` 도착 | `REJECTED`(`ALREADY_CANCELED`), `REFUND` `NETTED`, 매입 대사 이슈 0건 |
| Q-6' | Q-6에서 내부 취소 시도가 아직 UNKNOWN(취소 원장 없음)인 채 대사 → 복구로 취소 확정 뒤 대사 | `ACQUISITION_REJECTED` OPEN → RESOLVED |
| Q-7 | 포인트 단독 결제, 복합결제(카드 80,000 + 포인트 20,000), 보상 취소로 FAILED가 된 복합결제 | 포인트 원장은 청구 0건. 복합결제는 카드 80,000원만 청구. 보상 취소 건은 승인·취소 원장이 고객 취소와 같은 규칙으로 청구된다 |
| Q-8 | 같은 결제사의 `SUBMIT_ACQUISITION` 동시 2건(영업일이 달라도) | 하나는 409, 청구 행은 원장당 1건 |
| Q-9 | 결제사 A·B에 각각 결제 | 청구가 원승인의 결제사로만 간다. A의 실행이 B의 청구를 만들지 않는다 |
| Q-10 | D의 청구가 `UNKNOWN`(Mock에 도착하지 않음)인 채 D+1의 ①~④를 마침. D+2에 5.1의 순서 그대로 ①(D+1)~④(D+1) | D+1 대사: `NOT_ACQUIRED` WAITING. D+2: ①이 D의 청구를 다시 보내 접수, Mock은 D+1의 매입으로 기록, ③(D+1)이 그 결과를 적재. 대사 뒤 `NOT_ACQUIRED` RESOLVED, `ACQUISITION_LATE` OPEN. 일별 작업 외에 이전 영업일의 적재 작업을 따로 실행할 필요가 없다 |
| Q-10' | D+1 ①에서 D의 청구가 timeout(`UNKNOWN`). D+1 ③이 D의 파일을 받은 뒤에 Mock이 그 요청을 접수(매입 영업일 D). D+2에 5.1의 순서 그대로 실행 | D+2 ①이 `ACCEPTED` 확인, D+2 ③이 D+1의 파일과 함께 D의 파일을 다시 받아 그 결과를 적재. 대사 뒤 `NOT_ACQUIRED` RESOLVED, `ACQUISITION_LATE` 없음 |
| Q-11 | 접수된 청구를 같은 `requestId`로 다른 날 재전송 | Mock이 처음 정한 매입 영업일을 그대로 돌려주고 매입 결과 파일도 바뀌지 않는다(Mock 모듈 테스트로도 확인) |

**적재**

| ID | Given / When | Then |
|---|---|---|
| I-1 | 같은 파일을 두 번 적재 | 두 번째는 아무것도 하지 않음. `import_file` 1건, 레코드 수 동일 |
| I-2 | 적재 중 두 번째 청크에서 중단(테스트가 실패시킴) → 대사 → 같은 파일 재적재 → 대사 | 중단 뒤 `LOADING`이고 대사는 그 파일의 레코드를 보지 않는다. 재적재 뒤 `LOADED`, 누락·중복 0건, 대사가 그 레코드를 평가한다 |
| I-2' | 매입 결과 파일 A가 첫 청크 뒤 중단(`LOADING`) → 같은 영업일에 A의 행 전부와 새 행을 담은 해시 다른 파일 B 적재 → 대사 | B 적재가 A를 먼저 저장된 원본으로 끝낸다. A·B 모두 `LOADED`, 모든 레코드가 대사에 보인다 |
| I-2'' | D의 매입 결과 파일 A가 중단(`LOADING`) → D+1의 정상 파일 B 적재 → 대사 | B 적재가 영업일이 다른 A를 먼저 끝낸다. A·B 모두 `LOADED` |
| I-2''' | 같은 결제사·같은 종류의 파일 두 개(영업일 다름)를 동시에 적재 요청 | 하나는 409. 두 적재가 같은 레코드를 동시에 다루지 않는다 |
| I-3 | 같은 영업일에 한 행의 금액만 다른 파일 B를 다시 적재(100,000 → 110,000) → 또 다른 금액의 파일 C 적재(120,000) → B를 다시 적재 | 기존 레코드 그대로. `SOURCE_CONFLICT` 2건: B의 행(기존 100,000, 새 110,000), C의 행(기존 100,000, 새 120,000). 각 이슈의 금액과 `source_ref`의 파일·줄 번호가 같은 행을 가리킨다. B 재적재로 늘지 않는다. 대사 뒤에도 `OPEN` |
| I-3' | 거래 내역의 (`A`, `AUTH`, `123`)과 매입 결과의 (`A`, `123`)이 각각 상충, `:`가 든 외부 ID의 상충 | `SOURCE_CONFLICT`가 건마다 따로 생기고 `source_ref`가 서로 다르다 |
| I-4 | 꼬리행의 행 수 또는 합계가 다른 파일, 중간이 잘린 파일, 머리행의 종류·영업일·출처가 다른 파일, 머리행 항목 수가 다른 파일, `acquisitionDate`가 머리행 영업일과 다른 행이 든 매입 결과 파일, `occurredAt`이 영업일 구간 밖인 행이 든 거래 내역 파일 | 400(또는 작업 실패), `import_file` `REJECTED`, 레코드 0건 |
| I-5 | D+1에 매입 결과 파일 D를 받은 뒤, 같은 D+1 안에 D의 청구가 더 접수되어 다시 받아 적재 | 새 행만 삽입, 기존 행은 중복으로 건너뜀, 상충 0건. `import_file` 2건 |
| I-5' | `IMPORT_ACQUISITIONS(D)` 한 번 실행 | D와 D−1 두 파일을 받는다. D−1이 전과 같으면 `import_file`이 늘지 않는다. 둘 중 하나의 내려받기가 실패하면 작업은 `FAILED`이고 성공한 쪽의 적재는 유효하다 |
| I-6 | 대소문자만 다른 외부 ID 두 행 | 서로 다른 레코드로 적재 |
| I-7 | 쉼표·큰따옴표·줄바꿈이 든 요청 ID로 Mock 승인 → 거래 내역 내보내기 → 적재 | 파일이 거부되지 않고 ID가 원래 값으로 복원된다 |
| I-8 | 끝나지 않은 영업일의 파일 적재를 앱에 요청 / 앱 시계만 앞서 있어 앱 검증은 통과하고 Mock이 거부 | 400(앱의 사전 검증, Mock 호출 없음) / Mock 409 → 작업 `FAILED`, 502. Mock 직접 호출의 409는 Mock 모듈 테스트에서 본다 |

**매입 대사와 이슈 수명**

| ID | Given / When | Then |
|---|---|---|
| M-1 | Mock 매입 `REJECT` | `ACQUISITION_REJECTED` OPEN |
| M-2 | Mock 매입 `DELAY` 1일 | D+1 대사: `NOT_ACQUIRED` WAITING. 결과 파일 D+1 적재 후: `NOT_ACQUIRED` RESOLVED, `ACQUISITION_LATE` OPEN |
| M-3 | 청구 없는 매입 결과(테스트가 Mock에 직접 청구), A사 청구의 `requestId`를 가진 행을 B사 파일에 넣은 변조 업로드, `NETTED` 청구의 `requestId`를 가진 결과 행을 넣은 변조 업로드 | 셋 다 `UNEXPECTED_ACQUISITION` |
| M-3' | 청구가 `CREATED`·`submit_count = 0`인데 그 `requestId`의 `ACQUIRED` 결과(금액·종류 같음)를 변조 업로드. 이어서 (가) 대사 → 청구 전송(Mock 접수) → 대사 (나) 대사 없이 청구 전송 → 대사. 시계는 처음부터 끝까지 옮기지 않는다(모든 시각이 같다) | 두 순서 모두 끝 상태가 같다. `UNEXPECTED_ACQUISITION` OPEN(먼저 온 결과는 정상으로 인정되지 않는다). Mock의 정상 결과를 적재하기 전이면 `NOT_ACQUIRED`도 기한 규칙대로 있다 |
| M-3'' | 한 청구에 `REJECTED` 결과 적재·대사 → 외부 매입 ID가 다른 `ACQUIRED` 결과 추가 적재·대사. 반대 순서도 | 두 순서 모두 끝 상태는 `ACQUISITION_REJECTED` OPEN, `DUPLICATE_ACQUISITION` OPEN |
| M-4 | 매입 결과 변조: `PURCHASE` 청구의 결과 `kind`를 `REFUND`로 / 금액 변경 | `ACQUISITION_KIND_MISMATCH`(금액·지연 이슈 없음) / `ACQUISITION_AMOUNT_MISMATCH` |
| M-5 | 정상 매입으로 이슈 없이 대사한 뒤, 다음 날 같은 `requestId`의 중복 결과가 든 파일 적재 → 대사 | `DUPLICATE_ACQUISITION` OPEN(이미 정상 판정된 단위가 다시 평가된다) |
| M-6 | 금액이 다르고 매입 영업일도 늦은 결과 | `ACQUISITION_AMOUNT_MISMATCH`와 `ACQUISITION_LATE`가 각각 OPEN |
| F-1 | 결제사 A의 D 거래 내역 내려받기가 실패한 채(502) `RECONCILE(D)` → 기한 경과 뒤 대사 → 파일 적재 뒤 대사. 내부 원장은 없고 Mock에는 A-1의 승인이 있다 | `SOURCE_FILE_MISSING` WAITING → OPEN → RESOLVED, 그리고 적재된 행에서 `INTERNAL_MISSING` OPEN. 어느 시점에도 이슈 0건이 아니다 |
| F-2 | 거래가 없던 날의 빈 파일 두 종류를 적재하고 대사 / 결제사 B의 파일만 빠짐 | `SOURCE_FILE_MISSING` 없음 / B의 두 파일에 대해서만 생긴다 |
| R-1 | 같은 상태에서 `RECONCILE` 2회 | 이슈 행 수·상태·`first_seen_at` 동일, `last_seen_at`만 갱신 |
| R-2 | RESOLVED된 이슈의 조건이 다시 생김 | 같은 행이 OPEN, 새 행 없음 |
| R-3 | `RECONCILE` 중 다른 작업 요청, 다른 작업 중 `RECONCILE` 요청 | 둘 다 409 |
| R-4 | 대사가 중간에 실패(테스트가 실패시킴) → 재실행 | 첫 실행 뒤 `reconciled_at` 비어 있음. 재실행 뒤 결과가 한 번에 성공한 경우와 같다 |
| X-1 | Phase 3의 P-6a 상태(POINT Leg FAILED, 예약 HELD) | `ORPHAN_POINT_RESERVATION` OPEN, 포인트 행 변화 없음. I-04 검사는 Phase 3 설계 6장의 "불일치를 주입하는 테스트" 기준(주입 직후 스냅숏과 같음)을 쓴다 |
| J-1 | `RUNNING`으로 남은 실행, lease 전 / lease 후 재실행 | 409 / 이전 실행 `ABANDONED`, 새 실행 성공 |
| J-2 | 청구 전송 중 lease가 만료돼 새 실행이 그 청구를 `ACCEPTED`로 확정한 뒤, 이전 실행이 timeout 결과를 들고 돌아옴 | 청구는 `ACCEPTED` 그대로. 이전 실행은 더 쓰지 않고 멈춘다 |
| J-3 | 이전 대사가 lease 만료 뒤 돌아와 이슈를 쓰려 함(그 사이 새 대사가 끝남) | 이전 실행은 아무것도 쓰지 못한다. 이슈·`reconciled_at`은 새 대사의 결과 그대로 |
| O-1 | 이슈 조회 API | `sourceRef`와 처리 구분이 응답에 있고 `handling`으로 걸러진다 |

**Mock 계약(Mock 모듈 테스트)**: 청구 접수 표의 각 행. 매입 영업일 규칙(제때 접수, 하루 넘게 늦은 접수, 재전송 시 불변). 같은 원승인에 서로 다른 `requestId`의 `PURCHASE` 동시 2건, 같은 취소에 서로 다른 `requestId`의 `REFUND` 동시 2건은 각각 하나만 ACCEPTED. 끝나지 않은 영업일의 파일 요청은 409. 장애 주입 네 종류의 효과.

**공통 검사**: 모든 정산 인수 테스트는 끝에 결제·포인트 쪽 행이 대사 전과 같은지 확인한다(반목표 1). 기존 I-04 검사 도우미도 그대로 부른다(X-1은 위 기준).

**단위**: 영업일 경계(23:59:59.999999, 00:00:00 한국 시간), CSV 파서(인용 규칙과 형식 오류 각각), `source_ref` 인코딩, 청구 생성 표의 각 행, 이슈 상태 전이.

**회귀**: 기존 T01~T08과 Phase 1~3 테스트는 그대로 통과해야 한다. Mock V3는 기존 승인·취소 계약을 바꾸지 않는다. `IntegrationTest`의 테이블 정리 목록에 V9 테이블을 FK 순서대로 넣는다.

## 7. 빌더에게 맡기는 것

- 엔티티·리포지토리·서비스의 구성과 이름. 단 5장의 동작과 3장의 패키지 의존은 지킨다. PDF p.19의 `settlement/{domain,application,batch,infrastructure}` 구분을 따른다.
- Mock V3의 테이블 구성. 5.3의 계약만 지킨다.
- `settlement_job_run`의 배타 구현(5.8).
- 대사를 집합 쿼리로 할지 행 단위로 할지. 다만 평가가 전체 테이블을 훑지 않게 인덱스를 둔다.
- 결제·포인트 읽기 전용 쿼리의 형태(네이티브 SQL 또는 조회 전용 프로젝션).
- CSV 파서를 직접 쓸지 라이브러리를 쓸지.
- `detail` 컬럼의 형식, 실행 요약의 필드 이름, 목록 API의 정렬과 페이지 크기.
- `reconciliation_issue.business_date`에 넣을 값(처음 발견한 평가 영업일을 권한다).
- 테스트에서 중단을 만드는 방법(테스트 전용 훅 또는 실패하는 대역)과 변조 업로드 도우미. 운영 코드에 장애 주입 경로를 넣지 않는다.
- 태스크 분할 순서. Mock V3가 먼저여야 앱 쪽 인수 테스트를 쓸 수 있다.

## 8. 결정 기록에 추가할 것

- `decisions.md` "Phase 4a 정산 대사 결정" 절: 4장의 세 선택, Phase 4를 4a·4b·4c로 나눈 경위, Spring Batch 미사용.
- 5.2 영업일(한국 시간, 내부 확정 시각 기준)과 승인 대사가 날짜가 아닌 키로 맞추는 이유.
- 5.3 파일 변조를 Mock이 아니라 테스트의 업로드로 만드는 이유.
- 5.4에서 PDF에 더한 테이블·컬럼과 이유.
- 5.5 적재 규칙: 상충 행을 덮지 않는 것, 같은 출처의 적재를 직렬화하고 중단된 파일을 먼저 끝내는 것, 대사가 `LOADED` 파일의 레코드만 읽는 것.
- 5.6 청구 단위(원장 한 줄), `NETTED`와 `submit_count = 0` 조건, 재전송으로 확정(조회 API 없음)과 그 전제(Mock의 `requestId` 멱등).
- 5.7 평가 단위와 평가 대상 네 묶음, 파일 미도착 이슈, 전송보다 먼저 온 결과의 판정 방식, 이슈 상태 세 가지와 처리 구분, 모든 대기에 기한이 있다는 것, "평가하지 않은 것은 해소가 아니다", 수동 종결이 4c라는 것.
- 5.8 대사와 다른 작업의 배타, 실행 소유 확인.
- `decisions.md` "HTTP 응답 코드" 표: 409 `SETTLEMENT_JOB_RUNNING`, 502 `SETTLEMENT_SOURCE_UNAVAILABLE`.
- README: 일별 실행 순서(5.1), 운영 API 예시, 이슈 유형 표와 대응 절차, 파일 형식, 영업일 시간대와 시계를 앱과 Mock에서 같게 두는 전제. "포인트 이상 예약 대조" 절에 대사 이슈로도 잡힌다는 것을 더한다.

## 9. 이월

- **Phase 4b**: Mock의 지급 그룹과 지급 예정 파일, 은행 입금 파일, `payout_record`·`deposit_record`, 수수료 정책 테이블과 계산(합산 후 한 번 절사), 입금 대사, T09의 입금 부분. 커밋 `e15579c`의 이 문서(5.3, 5.4, 5.5, 5.7 입금 대사, 6장 D-1~D-9)에 리뷰를 거친 초안이 있다. 그 초안에서 4b가 이어받을 결정은 다음과 같다.
  - 지급 예정 파일을 내보내면 그 영업일 이하가 닫히고, 닫힌 뒤 접수된 청구는 다음 영업일 매입으로 넘어간다. 닫기와 접수는 직렬화한다. 상태를 바꾸는 GET이므로 HEAD는 405, 응답은 `no-store`다.
  - 매입 결과 파일에 최종본 표시(`FINAL`/`PARTIAL`)와 지급 그룹 ID를 더한다. 지급 대상액·수수료 비교는 최종본이 적재된 뒤에만 한다(`PAYOUT_UNVERIFIED`).
  - 입금 차이는 지급 대상액·수수료·입금액 세 층으로 따로 비교한다. 지급 예정이 통째로 오지 않은 그룹도 평가 대상이다(`PAYOUT_MISSING`). 부분 입금도 예정일까지는 대기다.
  - 지급 예정 행의 가맹점 ID를 검증한다.
- **Phase 4c**: 영업일 마감·스냅샷·조정·정책 버전 교체와 고정, 이슈 수동 종결과 사유, 일별 스케줄 실행·비동기 실행.
- 잘못 실패 처리된 승인의 환불, 이상 예약 해제, 보상 취소의 운영 조치 API → Phase 4 이후 별도 단계(사용자 결정).
- 음수 지급의 상계, 주말·공휴일 영업일 달력, 다중 가맹점·통화, 부분 취소.
- 매입 지연 건수, 불일치 이슈의 평균 처리시간 지표(PDF p.17)와 10만 건 배치 측정 → Phase 5.
- `import_file.content`의 장기 보관 기준(지금은 DB에 원본 전체). PDF p.16 "정산 집계 부하와 장기 보관 기준을 측정" → Phase 5.
