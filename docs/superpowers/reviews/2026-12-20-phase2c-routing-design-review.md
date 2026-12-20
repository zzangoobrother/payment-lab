# Phase 2c 설계 리뷰 — 다중 결제사 라우팅과 Circuit Breaker

2026-12-20 · P1 2건, P2 2건 · 구현 계획 작성 전 P1 두 건 해소 권장

## Claude Code 작업 요청

[Phase 2c 설계서](../specs/2026-12-20-phase2c-routing-design.md)와 기존 결제 코드를 대조하고 타당한 지적을 **설계 본문과 §6 테스트 계획에 반영**한다. 이번 작업 범위는 설계서 수정이다. §8 사용자 결정을 유지하고, 설계자 판단과 운영 절차가 본문과 일치하는지 확인한다. 완료 후 항목별 변경 위치와 미반영 사유, 남은 결정을 보고한다.

승인 전 SENDING과 복구 작업 커밋, TX2'의 원자적 시도 교체, 응답 유실 시 원거래 결제사 조회만 허용하는 원칙을 유지한다. 연결 실패 우회를 끄면 Unknown으로 분류하는 규칙, 기존 멱등 해시 호환성, 멱등 재생과 상태 검증이 503보다 우선하는 계약도 유지한다.

## P1 — 구현 전 수정

### P1-1. OPEN 결제사가 라우팅에서 영구 제외될 수 있다

§5.5, §5.7, §5.8, §7

라우터가 OPEN 결제사를 후보에서 제외하면 해당 회로에 호출 허가를 요청할 기회가 없다. [Resilience4j 공식 문서](https://resilience4j.readme.io/docs/circuitbreaker)에 따르면 `automaticTransitionFromOpenToHalfOpenEnabled`의 기본값은 false다. 이 경우 대기 시간이 지나도 호출이 있어야 HALF_OPEN으로 전환된다. 취소는 상태만 읽고 조회는 회로를 통과하지 않으므로 A가 정상화돼도 취소가 계속 막힐 수 있다. 두 회로가 모두 열리면 신규 승인도 계속 503이다.

- §5.5에 `automaticTransitionFromOpenToHalfOpenEnabled(true)`를 명시한다. OPEN 유지 시간이 지나면 트래픽 없이도 HALF_OPEN으로 이동하고 이후 승인 결과로 복구 여부를 판단한다.
- FORCED_OPEN은 자동 복구 대상에서 제외한다. 자동 전이 테스트는 실제 실패를 누적해 일반 OPEN을 만든다.
- §7에 자동 전이 조건과 HALF_OPEN에서 승인·취소가 각각 어떻게 동작하는지 적는다.

### P1-2. 취소 재시도 시 활성 시도가 원승인을 가리키지 않는다

§5.8 · [PaymentLeg.restoreApproved](../../../src/main/java/com/paymentlab/payment/domain/PaymentLeg.java#L107) · [CancelPreparation.start](../../../src/main/java/com/paymentlab/payment/application/CancelPreparation.java#L112) · [PaymentAttemptRepository](../../../src/main/java/com/paymentlab/payment/infrastructure/PaymentAttemptRepository.java#L22)

취소가 확정 미처리되면 Payment는 PAID, Leg는 APPROVED로 돌아가지만 activeAttemptId는 CANCEL / NOT_SENT를 가리킨다. 새 키로 재시도할 때 활성 시도에서 AUTHORIZE / SUCCEEDED를 찾으면 정상적인 취소가 막힌다.

§5.8의 원거래 결제사 결정 문구를 다음과 같이 바꾼다.

> 취소 TX1에서 기존 상태 판정과 Leg 잠금 후 findAuthorizationReferenceByLegId로 승인 원장에 연결된 시도를 조회한다. reference.provider()로 회로를 검사하고 OPEN 또는 FORCED_OPEN이면 503으로 롤백한다. 허용 시 같은 참조의 provider와 extTxId로 취소 요청을 구성한다.

기존 활성 시도 복원 규칙과 취소 멱등 재생 순서를 유지한다.

## P2 — 설계 보완

### P2-1. 모든 호출 허가가 소진된 경우의 응답과 멱등 계약을 명시한다

§5.4, §5.5, §5.7, §5.9, §8

A와 B가 모두 HALF_OPEN이고 각각 허용된 3건이 진행 중이면 TX1에는 후보가 있지만 호출 직전에 양쪽 모두 거절될 수 있다. 모든 Bulkhead가 포화된 경우에도 외부 호출 없이 결제가 종료된다. 기존 설계를 유지하면 다음과 같다.

| 상황 | 응답 | 재요청 |
|---|---|---|
| TX1에서 후보 없음 | 503, 결제·멱등 행 없음 | 같은 키로 다시 시도 가능 |
| TX1 이후 모든 후보에서 허가 거절 | 201 FAILED, 주문 활성 결제 해제 | 같은 키는 FAILED 재생, 재결제는 새 키 필요 |

두 번째 경우도 전체 NotSent 계약에 포함한다고 명시한다. HALF_OPEN 허가 소진은 CIRCUIT_OPEN에 포함하는 것으로 제안한다. Bulkhead 포화는 BULKHEAD_FULL로 기록하고 이미 얻은 회로 허가를 반납한다. 두 경우 모두 회로 성공·실패 통계에서 제외한다.

### P2-2. 정책 버전과 규칙을 하나의 불변 스냅샷으로 교체한다

§5.2, §5.7, §7

버전과 규칙을 따로 갱신하면 새 버전과 이전 규칙이 한 결제에 섞여 경로 선택 근거를 재현할 수 없다.

- 운영자가 기존 버전을 비활성화하고 새 버전을 활성화하는 작업은 한 DB 트랜잭션에서 수행한다.
- 캐시는 활성 버전을 한 번 읽고 그 버전으로 규칙을 조회한다. 검증을 마친 버전과 규칙을 하나의 불변 객체로 묶어 참조를 한 번에 교체한다. 갱신 실패 시 이전 객체를 유지한다.
- TX1에서 한 번 읽은 스냅샷으로 정책 버전과 후보 순서를 고정한다. TX2'에서는 남은 후보의 회로 상태만 다시 확인한다. 진행 중인 결제에는 새 정책을 적용하지 않는다.

## §6에 추가할 검증 시나리오

| 우선순위 | 시나리오 | 기대 결과 |
|---|---|---|
| P1 | A OPEN 후 승인 트래픽 없이 대기 시간 경과 | HALF_OPEN 전환, A 승인 3건 성공 후 CLOSED |
| P1 | A·B 모두 OPEN으로 503 발생 후 대기 시간 경과 | 수동 초기화 없이 같은 키로 신규 승인 성공 |
| P1 | 취소 확정 미처리 후 새 키로 취소 | 원승인 결제사 OPEN이면 503과 새 시도·멱등 행 0건, 복구 후 같은 키로 원거래 취소 성공 |
| P1 | A 연결 실패 후 B 승인 응답 유실 | 202 UNKNOWN, B에만 복구 조회, PAID 확정 및 AUTH 원장 1건 |
| P1 | A 연결 실패 후 B 승인 성공 및 취소 | B 원거래 ID로 취소, A 취소 0건 |
| P2 | 모든 Bulkhead 포화 | 외부 승인 0건, 각 시도 BULKHEAD_FULL, 201 FAILED 및 같은 키 재생 |
| P2 | 모든 HALF_OPEN 허가 소진 | 외부 승인 0건, 거절은 회로 집계 제외, 기존 진행 건의 정상 완료로 회로 복구 |
| P2 | A 시도와 TX2' 사이 정책 교체 | 기존 결제의 두 시도는 같은 구버전과 기존 후보 순서 유지, 신규 결제는 새 정책 적용 |
