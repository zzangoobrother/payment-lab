# Phase 2b 카드 전액 취소와 복구 작업 격리 구현 계획 리뷰

2026-12-19 · **수정 후 구현 착수 권장** · High 2건, Medium 4건, Low 2건

## Claude Code 작업 요청

[구현 계획](../plans/2026-12-19-phase2b-cancel.md)을 [최신 설계](../specs/2026-12-19-phase2b-cancel-design.md), [설계 결정](../../spec/decisions.md), 현재 코드와 대조한다. 아래 항목을 검토하고 타당한 수정은 각 Task의 변경 파일, 인터페이스, 구현 단계와 테스트에 함께 반영한다. 이번 작업 범위는 **구현 계획 문서 수정까지**다. 코드 작성, 마이그레이션 적용, 커밋은 진행하지 않는다.

Task 1~10의 구성, Task 3의 동작 보존 리팩터링과 Task 8의 동작 변경 분리, 트랜잭션 밖 결제사 호출, 복구 중 승인·취소 재전송 금지를 유지한다. [이전 설계 리뷰](2026-12-19-phase2b-cancel-design-review.md)의 항목 번호와 이 문서의 번호는 독립적이다. 기존 계획에 적힌 설계 리뷰 참조를 바꾸지 않는다.

수정 후 각 ID별로 반영한 Task와 검증 방법을 보고한다. 권고를 채택하지 않았거나 설계 변경이 필요한 경우 근거와 남은 결정을 적는다. 아래 줄 번호는 검토 당시 519줄인 계획 기준이다. 이번 리뷰는 정적 검토이며 아래 시나리오는 구현 시 검증할 항목이다.

## 구현 전 우선 해결할 문제

### H-1. 원거래 ID의 비교 규칙이 다르면 중복 취소가 가능하다

**Task 1·2 · 계획 L83–84, L114, L153**

[Mock V1](../../../mock-gateway/src/main/resources/db/migration/V1__mock_authorization.sql)의 ext_tx_id는 기본 collation을 상속한다. [Docker 설정](../../../docker-compose.yml#L15)은 utf8mb4_0900_ai_ci이고, 신규 취소 테이블의 원거래 ID와 성공 취소 유일 키는 utf8mb4_0900_bin이다.

원 승인 A-abc123을 취소한 뒤 다른 요청 ID로 a-abc123을 보내면 승인 조회는 같은 행을 찾을 수 있다. 요청 문자열을 그대로 취소 조회·저장에 쓰면 기존 성공 행을 놓치고 유일 제약도 통과한다. 같은 원거래 행을 잠가도 이 차이는 남는다.

**수정 권고**

Mock V2에서 승인 ID와 취소 ID의 비교 규칙을 통일한다. 기존 V1은 유지한다.

```sql
ALTER TABLE mock_authorization
    MODIFY COLUMN ext_tx_id VARCHAR(64)
        CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    ADD CONSTRAINT uk_mock_authorization_ext_tx_id UNIQUE (ext_tx_id);
```

POST, 조회, HOLD 해제에서 동일한 규칙을 적용한다. 승인 행을 찾은 뒤에는 저장된 원거래 ID를 기준으로 기존 성공 취소를 확인한다.

**검증** — 대소문자가 다른 ID로 원 승인이 조회되지 않는지 확인한다. 정상 취소 후 대소문자만 바꿔 다른 요청 ID로 재시도해도 성공 취소가 한 건이어야 한다.

### H-2. Payment 잠금 전에 읽은 상태가 영속성 컨텍스트에 남을 수 있다

**Task 6 · 계획 L312, L331, L347**

존재 여부와 channel 확인에 findById를 쓰면 Payment가 잠금 전에 관리 상태가 된다. B가 PAID를 읽고 A가 CANCELING을 커밋한 뒤 B가 [findForUpdateById](../../../src/main/java/com/paymentlab/payment/infrastructure/PaymentRepository.java#L14)를 호출하면, 잠금 획득만으로 기존 엔티티 필드의 갱신을 보장하기 어렵다. Leg 검사에서 뒤늦게 실패하면 정상적인 202 응답을 놓칠 수 있다.

**수정 권고**

PaymentRepository를 변경 파일에 포함한다. 첫 조회는 channel 단일 컬럼만 반환하도록 한다. 결과가 없으면 멱등 행을 쓰기 전에 404로 종료한다. 멱등 조회 후 Payment를 잠그는 쿼리에서 엔티티를 최초 로딩하고 Leg를 잠근 뒤 상태를 판정한다.

**검증** — B의 channel 조회 직후 멈추고 A의 TX1을 커밋한다. A의 취소가 진행 중인 동안 B를 재개한다. B는 202이고 취소 Attempt와 Mock 호출은 각각 한 건이어야 한다. A가 먼저 CANCELED까지 커밋한 경우 B는 200이어야 한다.

## 계약과 구현 단계 보완

### M-1. 조회가 생성한 금액 없는 행의 POST 재생 규칙이 빠져 있다

**Task 1·2 · 계획 L83, L114, L140–142**

조회가 만든 NOT_PROCESSED와 CONFLICTED 행은 amount가 NULL이다. 양의 금액을 보내는 POST에 일반 금액 비교를 먼저 적용하면 저장된 판정 대신 REQUEST_ID_CONFLICT가 반환될 수 있다.

| 기존 행과 요청의 관계 | 기대 응답 |
|---|---|
| 원거래 ID 불일치 | 409 REQUEST_ID_CONFLICT |
| 원거래 일치, NOT_PROCESSED, amount NULL | 410 CANCELLATION_WINDOW_EXPIRED |
| 원거래 일치, CONFLICTED, amount NULL | 409 ALREADY_CANCELED |
| 원거래 일치, 저장 금액 존재 | 금액 일치 시 기존 판정 재생, 불일치 시 409 REQUEST_ID_CONFLICT |

**검증** — 조회로 각 행을 먼저 만든 뒤 같은 ID로 POST한다. HTTP 상태와 오류 코드, 저장 행 불변을 확인한다. 원거래 ID가 다른 경우도 포함한다.

### M-2. 반영 단계에서 작업 유형과 operation을 다시 검사해야 한다

**Task 3·7·8 · 계획 L172, L390, L421, L439**

[설계 §5.5](../specs/2026-12-19-phase2b-cancel-design.md#L278)는 외부 조회 전과 반영 시 두 번 검사한다. [기존 반영 검사](../../../src/main/java/com/paymentlab/recovery/application/RecoveryApplier.java#L131)에는 operation 비교가 없고 Task 8 구현 단계는 조회 전 검사만 명시한다.

Task 3은 기존 동작을 보존한다. Task 8에서 RecoveryGuard가 잠근 작업의 taskType과 Attempt의 operation을 선점 값과 각각 대조하도록 한다. INQUIRE_AUTHORIZATION ↔ AUTHORIZE, INQUIRE_CANCELLATION ↔ CANCEL만 허용한다. 정상적인 version·owner 변경은 실패 횟수에 넣지 않는다.

**검증** — 기존 조회 전 불일치 테스트를 유지한다. 조회 후 반영 직전에 operation만 바꾸고 선점 version·owner를 유지한 경우 결과를 적용하지 않고 TASK_OPERATION_MISMATCH를 기록하는 테스트를 추가한다.

### M-3. 반영 실패 횟수와 백오프 인덱스가 한 칸 어긋난다

**Global Constraints·Task 8 · 계획 L23, L417–418**

[RecoveryBackoff.nextDelay](../../../src/main/java/com/paymentlab/recovery/application/RecoveryBackoff.java#L28)는 0, 1, 2에 각각 5초, 15초, 60초를 반환한다. 첫 실패 후 증가한 값 1을 그대로 전달하면 첫 간격이 15초가 된다.

반영 실패에는 증가 전 횟수 또는 증가 후 횟수에서 1을 뺀 값을 전달한다. 기존 승인 조회의 retry_count 계산은 유지한다.

**검증** — jitter 배율을 1로 고정해 기본 상한 3에서 첫 실패 5초, 두 번째 15초, 세 번째 PARKED를 검증한다. 상한을 높인 경우 60초와 300초 상한도 확인한다.

### M-4. 승인과 취소의 source_ref가 같은 문자열이 될 수 있다

**Task 4·6 · 계획 L202, L226, L319**

[기존 승인 어댑터](../../../src/main/java/com/paymentlab/gateway/adapter/HttpPaymentGateway.java#L221)는 외부 거래 ID에 콜론을 허용한다. 승인 ID가 CANCEL:cx-1이고 취소 ID가 cx-1이면 계획의 두 source_ref가 모두 A:CANCEL:cx-1이다. 현재 Mock의 UUID 형식에서는 발생하지 않지만 허용된 입력으로 원장 유일 제약을 위반할 수 있다.

기존 승인 형식을 보존하면서 취소에 CANCEL:<provider>:<cancelExtTxId>를 쓰는 방안을 검토한다. 이 방식을 택하면 provider에 콜론을 허용하지 않고 CANCEL을 예약하는 등 두 형식이 겹치지 않는 조건도 명시한다. 기존 provider 값과 호환성을 확인한다. Task 4 도메인 단언과 Task 6 통합 테스트의 접두어 기대값을 함께 갱신한다.

**검증** — 위 두 ID를 사용해 승인·취소 원장을 모두 기록할 수 있고 동일 취소의 중복 기록은 거부되는지 확인한다.

## 테스트와 운영 정책 보완

### L-1. 동시 취소 테스트가 1초 안에 B가 실행된다고 가정한다

**Task 6 · 계획 L331**

DELAY_AFTER_SAVE 1000만으로는 느린 CI에서 B가 CANCELING을 읽도록 보장할 수 없다. 상태별 응답 검증에는 HOLD를 사용해 A의 202 이후 B의 202와 추가 호출 없음을 확인하고 release와 작업자 조회로 마무리한다.

실제 HTTP 호출이 진행 중인 경합은 별도 동기화 훅으로 A의 응답을 보류하고 B의 상태 판정 뒤 해제한다. HOLD는 즉시 202를 반환하므로 이 경합을 단독으로 검증할 수 없다.

### L-2. 반복 retry의 감사 로그 기준을 통일해야 한다

**Task 4·9 · 계획 L209, L459, L475**

[설계 §5.7](../specs/2026-12-19-phase2b-cancel-design.md#L362)은 작업이 바뀐 경우에만 기록한다. 계획은 성공할 때마다 기록하고 두 번 호출하면 두 행을 기대한다. 시계가 고정되면 두 번째 호출에서 next_run_at이 같아 작업 변경과 version 증가가 없을 수 있다.

운영자의 조작 이력을 위해 성공한 명령마다 기록하는 방안을 권장한다. 이 정책은 설계와 달라 별도 결정 사항으로 보고한다. 기존 설계를 유지한다면 실제 변경이 있는 경우와 없는 경우를 구분해 테스트 기대값을 정한다.

**검증** — 같은 시각에 두 번 호출한 경우와 시계를 전진시킨 경우의 작업 수, 감사 행 수, version을 각각 확인한다. 404·409의 감사 로그 미기록과 감사 저장 실패 시 전체 롤백은 유지한다.
