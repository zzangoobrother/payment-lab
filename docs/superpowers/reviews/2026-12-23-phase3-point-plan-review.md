# Phase 3 구현 계획 리뷰 — 포인트 원장과 복합결제

2026-12-23 · P1 3건, P2 4건, P3 2건 · 구현 착수 전 P1 세 건 해소 권장

## Claude Code 작업 요청

[구현 계획](../plans/2026-12-23-phase3-point.md)을 [설계서](../specs/2026-12-22-phase3-point-design.md)와 기존 코드에 대조하고 타당한 지적을 계획의 Files, Interfaces, 테스트, 통과 조건에 반영한다. 이번 작업 범위는 구현 계획서 수정이다. 설계 변경이 필요한 사항은 별도로 표시하고 항목별 반영 위치, 미반영 사유와 남은 결정을 보고한다.

[이전 설계 리뷰](2026-12-22-phase3-point-design-review.md) 7건의 반영 사항을 유지한다. 특히 보상 경로에서 포인트 행을 변경하지 않고, 결제사 호출 전 트랜잭션을 종료하며, 승인 재전송 금지를 지킨다. 아래 메서드명과 구현 방식은 제안이다.

## P1-1. 보상 취소를 전송하기 전에 결제 상태를 검증한다

Task 10 L392~403. [RecoveryWorker](../../../src/main/java/com/paymentlab/recovery/application/RecoveryWorker.java#L121)는 handler.inquire 후 handler.apply를 호출한다. SEND에서 operation만 검사하면 일반 CANCEL Attempt에 잘못 연결된 작업도 gateway.cancel을 호출한 뒤에야 RECOVERING 검사를 받는다. 결과를 폐기해도 외부 취소는 되돌릴 수 없다.

- 전송 직전 짧은 트랜잭션에서 작업 선점 정보, Payment RECOVERING, CARD Leg CANCELING, 활성 Attempt의 소속과 CANCEL·SENDING 상태, 원승인 거래 ID·결제사·금액을 검증한다. 검증한 값으로 요청을 구성하고 트랜잭션 종료 후 전송한다.
- 선점 상실과 데이터 불일치의 처리 방식을 구분하고, 반영 시에도 기존 검증을 유지한다.
- **검증** — RECOVERING이 아닌 결제, 비활성 Attempt, 종료된 Attempt, 선점 상실을 각각 재현한다. 모두 Mock 취소 호출 0회여야 한다.

## P1-2. CONFIRMED 재생에 기존 USE 근거가 필요하다

Task 3 L139, Task 7 L297~298. 예약 상태만 CONFIRMED로 바뀌고 USE가 없는데 성공을 반환하면 포인트 차감 없이 POINT AUTHORIZE와 PAID가 기록될 수 있다.

- 신규 확정과 재생을 구분한다. CONFIRMED 재생은 예약과 기존 USE의 회원·금액·POINT Leg 참조가 요청과 일치할 때만 성공으로 인정한다. 근거 누락·불일치는 포인트 행을 변경하지 않고 Blocked로 반환한다.
- 서비스의 동일 호출 재생과 카드 승인 반영 중 이미 CONFIRMED인 예약을 발견한 경우를 구분한다. 후자는 설계 §5.7의 HELD 조건을 적용할지 명시한다. 기존 payment_entry가 있을 때 중복 삽입을 막는 책임도 정한다.
- **검증** — CONFIRMED인데 USE가 없는 경우, USE 금액이 다른 경우, 정상 재생을 각각 검증한다. 잘못된 근거로 PAID가 되지 않고 정상 재생 후 USE와 POINT AUTHORIZE는 각각 1건이어야 한다.

## P1-3. I-02·I-03을 Leg별로 검증할 근거를 전달한다

Task 5 L218~219, Task 7·8. 승인 합계만 비교하면 CARD 80,000원과 POINT 20,000원에 승인액이 각각 70,000원과 30,000원이어도 통과한다. markCanceled는 CANCEL 목록만 받아 Leg별 AUTHORIZE와 직접 비교할 수 없다. [기존 금액 검증](../../../src/main/java/com/paymentlab/payment/domain/Payment.java#L188)의 범위를 유지한다.

- markCanceled에 승인 목록도 전달하거나 Leg별 승인·취소 근거를 묶어 전달한다. 일반 결제와 포인트 단독 결제 호출부를 함께 갱신한다.
- 결제 소속, Leg 누락·중복, 원장의 action·Leg 참조, Leg별 승인액과 취소액, 결제 총액, 카드 Attempt 근거를 어느 계층에서 검사하는지 명시한다.
- **검증** — 합계만 맞는 금액 교차, 다른 Leg의 원장, 중복·누락, 승인과 취소 금액 불일치를 거부하고 상태를 유지한다.

## P2-1. Task 6의 통과 조건을 Task 7 의존성과 맞춘다

Task 6 L265~283. legOrderDoesNotMatter는 복합결제 201을 기대하지만 POINT 확정은 Task 7에서 구현한다. Task 5의 단일 Leg 호출부만으로는 전체 결제 금액 검증을 통과할 수 없다.

- Task 6에서는 카드 UNKNOWN을 이용해 두 Leg 순서 모두 202와 예약 1건을 검증한다. 지연을 사용하는 동시성 테스트도 마지막 카드 결과까지 명시한다. 복합결제 201·PAID는 Task 7로 이동하거나 두 Task를 합친다.
- **검증** — 각 커밋의 전체 테스트가 후속 Task 코드 없이 통과하도록 실패 예상과 통과 조건을 갱신한다.

## P2-2. 기존 POINT 미지원 테스트를 새 계약으로 변경한다

Task 6 L249~250. [PaymentServiceIntegrationTest.pointLegIsNotSupportedYet](../../../src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java#L688)가 UNSUPPORTED_PAYMENT_METHOD를 기대한다. 수정 파일 목록에 추가한다.

**검증** — 계정 없는 회원의 POINT 단독 결제에서 INSUFFICIENT_POINTS와 승인 호출 0회를 확인한다. HTTP 422는 API 테스트에서 검증한다. 실제 미지원 조합의 400 검증은 유지한다.

## P2-3. 적립과 감사 로그를 같은 트랜잭션으로 묶는다

Task 4 L174~185. 적립 커밋 뒤 감사 로그 저장이 실패하면 같은 earnRef 재생 시 로그가 영구 누락될 수 있다. 현재 PointEarnService.earn의 Propagation.NEVER와 point → ops 의존 금지를 함께 고려한다.

- 예를 들어 ops 진입점에서 트랜잭션 외부 재시도를 조율하고 별도 트랜잭션 빈에서 포인트 적립과 신규 감사 로그를 함께 저장한다. 이때 NEVER는 외부 진입점으로 옮기고 내부 적립 메서드는 같은 트랜잭션에 참여시킨다. 호출부와 테스트용 적립 경로도 맞춘다.
- **검증** — 감사 로그 저장 실패 시 계정 변경·Lot·EARN이 전부 롤백된다. 같은 earnRef 동시 요청과 재생 후 신규 감사 로그와 EARN은 각각 1건이다.

## P2-4. 외부 취소 성공 직후 작업자 장애를 검증한다

Task 10 L410~415. 정상적인 응답 유실 처리와 달리 로컬 반영 전에 작업자가 종료되면 SEND 작업이 남는다. 재선점 테스트에서 HTTP 호출 횟수와 실제 취소 효과를 구분한다.

| 장애 주입 | 기대 결과 |
|---|---|
| 외부 취소 성공 후 반영 롤백 | 같은 Attempt와 cancelRequestId로 재시도 |
| 전송 후 lease 만료 및 재선점 | 전송이 반복되어도 실제 취소 효과와 카드 CANCEL 원장은 각 1건 |
| 이전 작업자의 결과가 뒤늦게 도착 | 새 선점자의 결과 보존, 중복 원장 없음 |
| SEND 완료와 조회 작업 생성 사이에 예외 | 두 변경이 함께 롤백되고 복구 가능한 작업이 남음 |

## P3-1. Lot 잠금 순서의 보장 근거를 명시한다

Task 2 L88, Task 3. 결과의 ID 정렬만으로 잠금 획득 순서를 단정하기 어렵다. 계정 잠금이 같은 회원의 변경을 직렬화한다는 전제를 명시하고 실제 SQL과 인덱스 실행 계획을 확인한다. ID 순서가 필수라면 그 순서를 보장할 조회 방법을 적는다.

**검증** — 같은 회원의 예약·확정·복원·적립 경합에서 교착 없이 완료되고 I-04가 성립하는지 확인한다.

## P3-2. 보상 상한 설정과 백오프 범위를 맞춘다

Global Constraints L24, Task 9·10. max-attempts는 설정값이지만 지연은 2회차 5초, 3회차 15초까지만 정의돼 있다. 허용 범위를 1~3으로 제한하거나 그 이후의 지연 규칙과 최대 지연을 정한다.

**검증** — 상한 1과 기본값 3에서 전송 횟수와 PARKED 전이를 확인한다. 4 이상은 선택한 정책에 따라 기동 시 설정 오류 또는 정의된 지연을 검증한다.
