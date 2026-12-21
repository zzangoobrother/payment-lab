# Phase 2c 구현 계획 리뷰 — 다중 결제사 라우팅과 Circuit Breaker

2026-12-20 · P1 2건, P2 3건 · 구현 착수 전 Task 7의 전이와 복구 작업 검사 보완 권장

## Claude Code 작업 요청

[구현 계획](../plans/2026-12-20-phase2c-routing.md)과 [설계서](../specs/2026-12-20-phase2c-routing-design.md)를 대조하고 타당한 지적을 계획의 Files, Interfaces, 테스트와 통과 조건에 반영한다. 항목별 변경 위치와 미반영 사유를 보고한다. 회로 자동 전이, 승인 원장 기반 취소, 결제별 정책 고정, 모든 후보 NotSent 시 201 FAILED 계약은 유지한다.

## P1-1. 기존 활성 시도 지정 메서드로는 우회할 수 없다

[Task 7 L301](../plans/2026-12-20-phase2c-routing.md#L301) · [PaymentLeg L65](../../../src/main/java/com/paymentlab/payment/domain/PaymentLeg.java#L65)

assignActiveAttempt는 PROCESSING이고 activeAttemptId가 null일 때만 성공한다. TX2' 진입 시 활성 ID는 #1이며 closeForFailover는 시도만 닫는다. 계획대로 #2를 지정하면 예외로 TX2'가 롤백되고 PaymentService가 202로 응답한다. B 호출은 매번 0건이다.

- Task 2 또는 7에 PaymentLeg의 우회 전용 교체 메서드를 추가한다. 최초 지정의 기존 검사는 유지한다.
- PROCESSING, 기존 활성 ID 일치, 같은 Leg의 이전 승인 NOT_SENT와 새 승인 SENDING을 확인하고 활성 ID를 교체한다. 이전 시도는 이번 요청의 미전송 사유만 허용한다.
- 정상 교체, 잘못된 이전 ID, 타 Leg 시도, 최초 지정 중복 거부를 단위 테스트한다. 통합 테스트에서 B 호출 직전 별도 트랜잭션으로 #1 NOT_SENT와 작업 DONE, #2 SENDING과 작업 PENDING, 활성 ID #2가 함께 커밋됐는지 확인한다.

## P1-2. 기존 잠금 결과로는 우회 가능한 복구 작업을 판별할 수 없다

[Task 7 L301–304](../plans/2026-12-20-phase2c-routing.md#L301) · [AttemptLocker L91](../../../src/main/java/com/paymentlab/payment/application/AttemptLocker.java#L91) · [RecoveryScheduling](../../../src/main/java/com/paymentlab/payment/application/RecoveryScheduling.java) · [RecoveryTask L109](../../../src/main/java/com/paymentlab/recovery/domain/RecoveryTask.java#L109)

lockAndVerify는 DONE만 빈 결과로 돌려주며 PARKED도 Locked로 반환한다. 작업자가 선점해도 상태는 PENDING이고 lockInquiry는 lease 정보를 반환하지 않는다. 따라서 기존 메서드만 사용하면 작업자가 이미 조회 중이거나 운영자가 격리한 작업을 닫고 다음 승인을 시작할 수 있다.

- Task 7의 선택 사항인 선점 조회를 필수 계약으로 바꾼다. payment 쪽 포트와 recovery 쪽 구현, 호출부 및 테스트를 Files에 포함한다.
- 동일 TX2'에서 작업 행을 잠근 뒤 PENDING이고 leaseUntil이 null 또는 now보다 이른 경우만 우회한다. 기존 claim과 동일하게 동시각은 유효한 선점이다. PARKED, DONE, 유효한 선점이면 변경 없이 종료한다. 기존 승인·취소 TX2의 PARKED 처리 규칙은 보존한다.
- 선점 중, 경계 시각, 만료, PARKED를 구분해 테스트한다. 차단 시 기존 시도와 작업 상태 유지, 새 시도와 B 호출 0건을 확인한다.

## P2-1. 복구를 끄면 정책 자동 갱신도 멈춘다

[Task 3 L150](../plans/2026-12-20-phase2c-routing.md#L150) · [RecoverySchedulingConfig L13–22](../../../src/main/java/com/paymentlab/recovery/worker/RecoverySchedulingConfig.java#L13)

현재 유일한 @EnableScheduling은 payment.recovery.enabled=true에 종속된다. false로 배포하면 초기 정책은 적재되지만 이후 SQL 전환이 반영되지 않는다. 수동 reload 테스트는 이 결함을 발견하지 못한다.

- 공통 스케줄링 활성화와 복구 작업자 등록 조건을 분리한다. 기존 설정 주석도 갱신한다.
- 복구가 꺼진 컨텍스트에서 짧은 갱신 주기로 정책을 바꾸고 수동 reload 없이 새 버전이 보이는지 폴링한다. RecoveryScheduler가 비활성인지도 확인한다.

## P2-2. 마지막 NotSent의 복구 작업 종료가 빠져 있다

[Task 4 L188](../plans/2026-12-20-phase2c-routing.md#L188) · [Task 7 L302](../plans/2026-12-20-phase2c-routing.md#L302) · [PaymentCompletion L50–65](../../../src/main/java/com/paymentlab/payment/application/PaymentCompletion.java#L50)

Task 2의 allRoutesNotSent는 시도·Leg·결제만 변경한다. Task 7은 교체되는 시도의 completeInquiry만 명시한다. 마지막 시도의 작업이 PENDING으로 남으면 이미 FAILED로 끝난 결제가 복구 대상에 다시 잡힌다.

- Task 4부터 최종 NotSent 분기에 allRoutesNotSent와 completeInquiry를 같은 TX2에서 실행한다고 명시한다.
- 단일 후보와 복수 후보 소진 모두 응답 직후 관련 작업 전부 DONE, 이후 복구 조회 0건을 검증한다.

## P2-3. 연결 실패 우회 비활성화의 결제 단위 검증이 없다

[Task 4 L204](../plans/2026-12-20-phase2c-routing.md#L204) · [설계 §6 L250](../specs/2026-12-20-phase2c-routing-design.md#L250)

어댑터 단위 테스트만으로는 설정 바인딩부터 결제 응답과 우회 여부까지 검증할 수 없다. Task 7 또는 9에 실제 설정 connect-failure-as-not-sent=false와 정책 [DEAD, B]를 사용하는 통합 테스트를 추가한다. 연결 거부 시 202 UNKNOWN, DEAD 시도 1건 UNKNOWN, 조회 작업 PENDING, B 승인 0건을 확인한다. 같은 설정에서 회로 허가 거절이나 Bulkhead 포화로 인한 우회는 유지한다.
