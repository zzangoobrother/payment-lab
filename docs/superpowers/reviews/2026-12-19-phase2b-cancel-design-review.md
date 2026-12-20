# Phase 2b 카드 전액 취소와 복구 작업 격리 설계 리뷰

2026-12-19 · **수정 후 구현 착수 권장** · High 2건, Medium 4건, Low 2건

## Claude Code 작업 요청

[Phase 2b 설계 문서](../specs/2026-12-19-phase2b-cancel-design.md)의 본문과 §6 검증 시나리오를 아래 리뷰에 따라 수정한다. H-1과 H-2의 정책을 먼저 정하고 §8 결정 기록 목록에도 반영한다. 이번 작업은 설계 문서에 한정한다. 수정 후 각 ID별로 반영한 절, 선택한 정책과 근거, 남은 쟁점을 보고한다.

승인·취소 작업자 통합, 결제사 미확정과 앱 반영 실패의 구분, 복구 중 외부 승인·취소 재전송 금지, Payment → Leg → Attempt → recovery_task 잠금 순서를 유지한다. 아래 권고는 설계안이며 다른 해법을 택하면 같은 검증 기준을 어떻게 만족하는지 적는다.

이번 리뷰는 설계 초안과 Phase 2a 코드·스키마를 대조한 정적 검토다. 줄 번호는 수정 전 초안 기준이다.

## 구현 전 해결할 문제

### H-1. 기한 만료 판정이 기존 취소 충돌을 가릴 수 있다

**관련 절** §5.1 L93–118, §5.5, §6

결제사에서 원거래가 이미 다른 요청으로 취소됐다고 가정한다. 앱이 새 취소 TX1 직후 호출 전에 중단되면 새 요청 ID에는 CONFLICTED 행이 없다. 기한 후 조회는 원거래를 식별하지 못해 NOT_PROCESSED를 저장하고 NOT_FOUND_FINAL을 반환한다. 앱은 이미 취소된 결제를 PAID로 되돌린다. 늦게 도착한 POST도 기한을 기존 취소보다 먼저 검사하므로 같은 문제가 생긴다.

**수정 권고**

- 취소 조회에 originalExtTxId를 추가하고 작업자가 원 승인 Attempt에서 값을 가져오는 경로를 적는다. 기존 요청 ID의 저장된 판정과 요청 내용 일치 검사는 유지한다.
- 새 ID의 POST와 조회 모두 기한 만료를 확정하기 전에 기존 성공 취소를 확인한다. 충돌이면 CONFLICTED를 보존하고 앱은 CANCELING을 유지한다.
- 다른 ID의 취소 성공과 tombstone 삽입이 경합할 때 원거래 단위로 판정 순서를 정하는 방법을 명시한다. 요청 ID별 기본키만으로는 서로 다른 두 행의 경합을 막지 못한다.
- 기존 409 이후 조회 테스트와 별도로 POST가 아예 도착하지 않은 경우를 검증한다.

### H-2. PARKED와 지연된 TX2의 경합 규칙이 없다

**관련 절** §5.3 L204–211, §5.6 L278–289, §6

TX1 후 요청 스레드가 지연되는 동안 lease가 만료되고 작업자 반영이 연속 롤백되면, 작업은 PARKED여도 활성 Attempt는 SENDING일 수 있다. 이때 늦은 TX2는 기존 Attempt 검사를 통과한다. [RecoveryTask](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java)의 기존 상태 변경 메서드는 PENDING을 요구하므로 그대로 호출하면 롤백될 수 있다.

**권장 정책** — 승인·취소 모두 기존 소속, 활성 시도, 상태 및 응답 검증을 통과한 경우에 적용한다.

| 작업 상태 | TX2 결과 | 처리 |
|---|---|---|
| PENDING | 확정 또는 미확정 | 기존 TX2 규칙 적용 |
| PARKED | 확정 | 도메인 전이와 필요한 원장 기록을 DONE 전이와 함께 커밋 |
| PARKED | Unknown 또는 금액 불일치 | PARKED 유지, 자동 재예약 금지 |
| DONE | 모든 결과 | 변경 없이 현재 상태 반환 |

PARKED에서 DONE으로 갈 때 parked_at, apply_failure_count, last_failure 처리와 늦은 TX2의 HTTP 응답을 명시한다. 실패 기록기가 TX2보다 늦게 잠금을 얻으면 완료된 작업을 다시 격리하지 않아야 한다.

## 설계 일관성

### M-1. 동시 취소가 항상 202로 끝나지는 않는다

**관련 절** §5.3 L201–202, §6 L350

A의 TX1 커밋 뒤 B가 Payment 잠금을 얻기 전에 A의 TX2까지 끝날 수 있다. A가 성공하면 B는 200을 받고, 거절되면 다른 키의 B는 PAID에서 새 시도를 시작할 수 있다.

보장 범위를 ‘진행 중인 취소 Attempt는 결제당 최대 1개’로 적는다. 202 테스트는 A의 외부 응답을 보류하고 B가 CANCELING을 읽은 뒤 응답을 해제한다. A의 성공·거절 확정 뒤 B가 잠금을 얻는 경우도 구분한다.

### M-2. 작업 유형과 Attempt operation 일치 검사가 빠져 있다

**관련 절** §5.5 L235–252, §5.6

[V3 스키마](../../../src/main/resources/db/migration/V3__recovery.sql)의 유일 제약은 같은 Attempt에 다른 유형의 작업이 연결되는 것을 막지 않는다. 잘못된 조회도 Mock에 tombstone을 만들 수 있다.

선점 결과에 operation을 포함한다. 외부 조회 전과 반영 시 INQUIRE_AUTHORIZATION ↔ AUTHORIZE, INQUIRE_CANCELLATION ↔ CANCEL 조합을 확인한다. 불일치는 TASK_OPERATION_MISMATCH로 기록하고 연속 실패 격리 규칙을 적용한다.

### M-3. 승인 작업 격리 시 PROCESSING도 가능하다

**관련 절** §5.6 L289

승인 TX1 직후 TX2가 누락되고 작업자 반영까지 계속 롤백되면 Payment와 Leg는 PROCESSING, Attempt는 SENDING이다. [RecoveryApplier](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L157)도 PROCESSING과 UNKNOWN을 모두 허용한다.

격리 자체는 Payment·Leg·Attempt를 변경하지 않는다고 명시한다. 미확정 승인은 PROCESSING 또는 UNKNOWN, 취소는 CANCELING일 수 있다. 불변식 위반으로 격리된 경우에는 이미 확정된 상태도 가능하다.

### M-4. 요청 거절의 금액 검증 계약이 일치하지 않는다

**관련 절** §5.1 L136–139, §5.2 L149, §5.3 L210–213

상태 전이 표는 거절 시 금액 일치를 요구하지만 요청 응답의 Rejected에는 금액이 없다. 요청 거절에도 amount를 포함해 조회와 검증 규칙을 통일하는 방안을 권장한다. 기존 계약을 유지한다면 요청 거절과 조회 거절의 확정 조건을 표에서 분리한다. Mock 응답, 포트, 어댑터, TX2 표와 테스트가 같은 규칙을 따르도록 한다.

## 문구와 테스트 보완

### L-1. 운영 재시도 반복 요청의 효과를 정확하게 적는다

**관련 절** §5.7 L315–326

반복 호출은 next_run_at, version, 감사 로그를 바꿀 수 있고 그사이 선점되면 409도 가능하다. ‘같은 요청을 여러 번 보내도 결과는 같다’를 ‘반복 요청은 새 복구 작업을 만들지 않는다. 작업 상태에 따라 실행 시각이 다시 변경되거나 409가 반환될 수 있다’로 수정한다.

### L-2. Mock PENDING 예약과 조회의 연결 방법을 정한다

**관련 절** §5.1 L123–132

예약은 originalExtTxId 기준이고 조회는 cancelRequestId 기준이다. 예약을 한 번 소비하고 판정 행도 쓰지 않으면 후속 조회가 PENDING 대상을 식별할 수 없다. 테스트 전용 대기 상태를 요청 ID에 연결하고 유지 시간, 해제 조건, 기한 경계에서의 판정과 초기화 동작을 명시한다.

## §6에 추가할 검증 시나리오

| 관련 항목 | 조건 | 기대 결과 |
|---|---|---|
| H-1 | 다른 취소 성공 후 새 취소 TX1 직후 중단, 기한 후 첫 조회 | CONFLICT, CANCELING 유지, PAID 복귀 없음 |
| H-1 | 이미 취소된 원거래에 기한이 지난 새 POST 도착 | 충돌 판정 보존, 후속 조회도 CONFLICT |
| H-2 | PARKED 뒤 유효한 TX2 성공 도착 | 권장안 기준 DONE, 성공 원장 1건 |
| H-2 | PARKED 뒤 TX2 Unknown 도착 | PARKED 유지, 자동 선점 없음 |
| H-2 | 격리 직전 실패 기록보다 TX2 확정이 먼저 커밋 | DONE 유지, 격리 WARN 없음 |
| M-1 | A 호출 중 B 진입 / A 거절 확정 뒤 새 키 B 진입 | 각각 202와 시도 1개 / 새 시도 허용 |
| M-2 | 작업 유형과 operation이 다른 행 주입 | 외부 조회 0회, 실패 기록 후 상한에서 PARKED |
| M-3 | 승인 SENDING에서 반영 연속 롤백 | PROCESSING과 SENDING 유지, 작업만 PARKED |
| M-4 | 요청·조회 거절 응답의 금액 누락 또는 불일치 | 선택한 계약에 따라 필수 검증 실패 시 PAID 복귀 금지 |
| §5.6 | 반영 실패 2회 → 정상 미확정 재예약 커밋 → 반영 실패 1회 | 연속 실패 1회, PENDING |
| §5.7 | 운영 retry 중 감사 로그 INSERT 실패 | 작업 변경과 감사 로그 모두 롤백 |

## 반영 결과

2026-12-19 · 8건 모두 반영, 반박 없음 · 설계 문서만 수정(코드 변경 없음)

코드 대조로 확인한 것: H-2는 `RecoveryTaskService`의 TX2 경로가 `RecoveryTask.requirePending`을 거치므로 PARKED 작업에서 예외 → TX2 롤백이 실제로 일어난다. M-2는 `ClaimedTask`에 operation 필드가 없다.

| ID | 반영한 절 | 선택한 정책과 근거 |
|---|---|---|
| H-1 | 5.1, 6, 8 | 새 판정을 쓰는 모든 경로(취소 POST, 조회 tombstone)가 `mock_authorization` 원거래 행을 `FOR UPDATE`로 잠가 원거래 단위로 직렬화한다. POST는 충돌 검사를 기한 검사보다 먼저 한다. 취소 조회에 `originalExtTxId`를 추가하고, 기한 후 무기록 조회는 잠금 뒤 원거래의 다른 성공 취소를 확인해 `CONFLICTED`/`CONFLICT`로 고정한다. 앱은 승인 Attempt의 `ext_tx_id`(AUTHORIZE 원장 경유)를 선점 TX에서 읽는다. 기존 요청 ID 판정 재사용과 내용 일치 검사는 유지한다 |
| H-2 | 5.3 "TX2와 작업 상태", 5.6, 6, 8 | 권장안 채택. PARKED + 확정 → 전이·원장과 DONE을 같은 TX에서 커밋(`apply_failure_count` 0, `parked_at`·`last_failure`는 이력으로 유지), 확정 응답 코드 반환. PARKED + Unknown·금액 불일치 → Attempt UNKNOWN(next_check_at 설정), 작업 PARKED 유지, 202. 실패 기록기는 version·state 검사로 TX2 뒤에 오면 아무것도 하지 않는다 |
| M-1 | 5.3, 6 | 보장을 "진행 중인 취소 Attempt는 결제당 최대 1개"로 고쳐 적고, 두 번째 요청 응답을 잠금 시점 상태별(202/200/새 시도)로 나눴다. 테스트는 `HOLD`로 A를 보류해 202 경로를 만든다 |
| M-2 | 5.5, 5.6, 6, 8 | `ClaimedTask`에 operation 포함. 외부 조회 전과 반영 시 유형↔operation을 확인하고, 불일치는 조회 없이 `TASK_OPERATION_MISMATCH` 반영 실패(상한에서 PARKED) |
| M-3 | 5.6 | 격리는 작업 행만 바꾼다고 명시. 승인은 PROCESSING/UNKNOWN(Attempt SENDING/UNKNOWN), 취소는 CANCELING, 불변식 위반 격리는 확정 상태일 수 있음 |
| M-4 | 5.1, 5.3, 6, 8 | 요청 응답의 `REJECTED`에도 `amount`를 넣어 조회와 계약을 통일. 두 경로 모두 금액 있음·일치일 때만 거절 확정, 누락은 검증 실패(Unknown/Failed), 불일치는 미확정 |
| L-1 | 5.7, 6 | 반복 요청의 효과를 권고 문구대로 고쳤고, 작업 변경과 감사 로그를 한 TX로 묶어 INSERT 실패 시 함께 롤백 |
| L-2 | 5.1, 6 | 예약 동작 `PENDING`을 `HOLD`로 바꿨다. 소비 시 cancelRequestId 행(`PENDING`)으로 고정하고, 해제 전까지 유지되며 기한 경계에서도 tombstone이 생기지 않는다. `release` admin API가 기한 검사 없이 정상 판정을 적용한다. 초기화는 예약과 행을 모두 지운다 |

### 남은 쟁점

- PARKED + TX2 Unknown인 작업은 자동 조회가 멈춘다. 격리 WARN과 운영 API로만 드러나고, 운영자의 retry가 있어야 다시 조회된다. 격리 원칙(앱 반영 실패는 사람이 본다)과 일치하지만 이 상태에서는 결제사 결과도 사람이 확인해야 한다.
- `CONFLICT`는 확정 근거가 아니므로 해당 결제는 CANCELING에 계속 머문다. 앱 밖에서 취소된 원거래를 CANCELED로 정정하는 기능은 "잘못 확정된 건의 정정"과 함께 이월된 범위(설계 9절)다.
- 취소 조회의 `originalExtTxId`는 PDF p.6의 `inquire(requestId)`를 넘어서는 계약 확장이다. 확정 미처리 판정에 필요한 정보라 2a의 `requestedAt`과 같은 근거로 추가했다.
