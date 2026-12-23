# Phase 3 Task 3 코드 리뷰 — 포인트 예약·확정·해제·복원

2026-12-23 · `2983b83`, `df6717e` · P1 1건, P2 2건 · **수정 후 승인 권장**

## Claude Code 작업 요청

[Task 3 구현 계획](../plans/2026-12-23-phase3-point.md#L132)과 [PointReservationService](../../../src/main/java/com/paymentlab/point/application/PointReservationService.java)를 대조하고 아래 세 상황을 [PointReservationServiceTest](../../../src/test/java/com/paymentlab/point/application/PointReservationServiceTest.java)에서 재현한다. 타당한 지적은 코드와 테스트에 반영한다. 인터페이스가 바뀌면 기존 호출부와 [Task 7](../plans/2026-12-23-phase3-point.md#L310)·[Task 8](../plans/2026-12-23-phase3-point.md#L345)의 호출 계획도 일치시킨다. 아직 구현하지 않은 후속 Task는 계획만 갱신한다.

재리뷰 시점에 서비스와 테스트는 df6717e 이후 변경이 없었다. Task 2의 V8은 예약 금액의 양수 제약과 상태 문자열을 다룬다. 이번 세 지적은 양수 금액과 정상 상태 문자열만으로도 재현된다.

## P1-1. 배분 Lot이 예약 회원의 자산인지 확인한다

[confirm·release·restore의 공통 Lot 조회와 잔액 검사](../../../src/main/java/com/paymentlab/point/application/PointReservationService.java#L197)는 Lot ID와 금액을 검사하지만 회원 소속은 확인하지 않는다. A와 B가 각각 5,000P를 예약한 뒤 A의 배분 행이 B의 Lot을 가리키면 금액 검사를 통과할 수 있다. A의 계정과 B의 Lot에서 동시에 차감되어 두 회원의 I-04가 깨진다.

- [PointLotRepository](../../../src/main/java/com/paymentlab/point/infrastructure/PointLotRepository.java)의 잠금 조회에 회원 조건을 추가하는 방안을 우선 검토한다. 계정 선잠금과 Lot ID 오름차순을 유지한다. 조회된 Lot이 모든 배분 ID를 포함하고 각각 기대 회원 소유인지 변경 전에 확인한다. 누락된 Lot도 명시적으로 처리한다.
- 확정은 `Blocked`, 해제는 `Skipped`로 반환하고 복원은 `IllegalStateException`으로 중단한다. 소속 불일치와 잔액 부족의 원인을 구분한다.
- **검증** — 확정과 해제는 두 회원 모두 충분한 예약분이 있는 상태로 만든다. 복원은 두 회원 모두 사용을 확정해 B의 Lot에도 복원 여유가 있도록 만든다. 각 테스트에서 SQL로 A의 배분 대상만 B의 Lot으로 바꾼다. 주입 직후와 호출 후 A·B 양쪽의 [snapshot](../../../src/test/java/com/paymentlab/support/PointInvariants.java)을 비교한다. 다른 검증에 먼저 걸려 통과하지 않도록 반환 사유도 확인한다.

## P2-1. 해제·복원 시 결제 원본의 회원과 금액을 대조한다

[release](../../../src/main/java/com/paymentlab/point/application/PointReservationService.java#L113)와 [restore](../../../src/main/java/com/paymentlab/point/application/PointReservationService.java#L149)는 legId와 now만 받는다. 실제 사용액이 20,000P인데 예약 금액과 배분 합계가 함께 30,000P로 변경되면 Lot에 복원 여유가 있는 경우 30,000P가 복원될 수 있다.

- 호출자가 Payment 회원 ID와 POINT Leg 금액을 전달하고 서비스가 예약과 대조하는 방안을 권장한다. 기대값은 결제 원본에서 가져온다. point 패키지에서 payment를 import하지 않는다.
- 복원 시 해당 POINT Leg의 USE 원장이 존재하고 회원·참조·차감액이 일치하는지 검증한다. 불일치하면 복원 전에 예외로 중단한다. 해제 불일치는 카드 실패 기록을 커밋할 수 있도록 `Skipped`로 처리한다.
- **검증** — 회원 불일치, 예약과 배분액을 함께 바꾼 경우, 복원 시 USE 누락·금액 불일치를 각각 만든다. 다른 예약이나 사용분을 같은 Lot에 두어 잔액·복원 한도 검사를 통과하는 조건에서 검증한다. 포인트 행은 그대로 유지되고 정상 RELEASED·RESTORED 재호출은 중복 변경이 없어야 한다.

## P2-2. 배분 합계가 long 범위를 넘어도 불일치로 판정한다

[sumsTo](../../../src/main/java/com/paymentlab/point/application/PointReservationService.java#L192)는 [Money.sum](../../../src/main/java/com/paymentlab/shared/money/Money.java)을 사용한다. 두 배분액이 Long.MAX_VALUE와 1이면 각각 양수이지만 합산 중 ArithmeticException이 발생한다. 확정·해제에서 카드 결과 반영 트랜잭션까지 롤백될 수 있다.

- 예약 금액에서 배분액을 하나씩 빼고, 남은 금액보다 큰 배분을 만나면 즉시 false를 반환하는 방식을 권장한다. 마지막 잔액이 0일 때만 일치한다. 공용 Money의 오버플로 검사와 실제 DB 오류 전파는 유지한다.
- **검증** — 서로 다른 두 Lot에 걸친 배분을 만든 뒤 SQL로 배분액을 Long.MAX_VALUE와 1로 변경한다. 확정은 `Blocked(ALLOCATION_MISMATCH)`, 해제는 `Skipped(ALLOCATION_MISMATCH)`, 복원은 배분 불일치에 따른 `IllegalStateException`을 확인한다. 세 경우 모두 주입 직후 snapshot을 유지한다.

## 완료 기준

기존 리뷰에서 예약 서비스 통합 테스트 27건이 통과했다. 재리뷰에서는 변경분만 확인했으며 위 세 상황은 코드 검토로 발견했다. 수정 후 다음 명령으로 신규 사례와 기존 동작을 검증한다.

```bash
./gradlew --offline :test --tests '*PointReservationServiceTest' --rerun-tasks
./gradlew --offline :test --rerun-tasks
```

호출자 트랜잭션 참여, HELD만 확정하는 규칙, 예약 이후 만료된 Lot의 확정, 복원 시 즉시 만료를 유지한다. 완료 후 지적별 변경 위치, 테스트 결과, 미반영 사유와 남은 결정을 보고한다.
