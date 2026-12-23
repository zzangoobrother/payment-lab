# Phase 3 Task 4 코드 리뷰 — 포인트 적립·잔액 조회 운영 API

2026-12-23 · `715f96e` · P1 0건, P2 1건, P3 2건 · **수정 후 승인 권장**

## Claude Code 작업 요청

[Task 4 구현 계획](../plans/2026-12-23-phase3-point.md#L180)과 [설계서 §5.8](../specs/2026-12-22-phase3-point-design.md#L217)을 대조해 아래 지적을 검토하고 타당한 항목을 코드와 테스트에 반영한다. 잔액 한도 초과의 응답 코드와 회원 ID 양수 제한은 리뷰 제안이다. 기존 계약을 확인하고 새로 채택한 정책과 보류한 결정을 구분해 보고한다.

적립과 감사 로그의 원자성, 만료 검사보다 먼저 수행하는 멱등 재생 판정, earnRef 충돌 시 롤백 후 새 트랜잭션에서 한 번만 재판정하는 흐름을 유지한다. 잔액 조회의 일관된 스냅숏과 available·spendable 구분도 유지한다.

## P2-1. 적립 후 잔액이 long 범위를 넘으면 HTTP 500이 발생할 수 있다

[PointEarnService L55~62](../../../src/main/java/com/paymentlab/point/application/PointEarnService.java#L55) · [PointAccount.credit](../../../src/main/java/com/paymentlab/point/domain/PointAccount.java#L75) · [Money.plus](../../../src/main/java/com/paymentlab/shared/money/Money.java)

잔액이 10,000P인 계정에 Long.MAX_VALUE를 적립하면 요청의 양수 검증은 통과한다. 이후 account.credit에서 Math.addExact가 ArithmeticException을 던진다. 트랜잭션은 롤백되지만 운영자는 한도 초과를 서버 장애로 받는다.

- 계정 잠금을 확보한 뒤 신규 적립액이 `Long.MAX_VALUE - balance`를 초과하는지 검사한다. 공용 Money의 오버플로 방어는 유지한다. 적립 한도 초과만 도메인 예외로 구분하고 운영 API에서 명시적인 4xx로 변환한다. 응답 예시는 `422 POINT_BALANCE_LIMIT_EXCEEDED`다.
- 같은 earnRef의 동시 요청에서는 최초 조회 이후 계정 잠금을 기다리는 동안 다른 요청이 잔액을 한도까지 채울 수 있다. 한도 검사 때문에 동일 요청의 200 재생이나 다른 내용의 409 충돌 판정이 가려지지 않도록 한다. 예를 들어 한도 초과를 반환하기 전에 해당 참조를 다시 조회할 수 있다.
- **검증** — 한도까지의 적립은 성공하고 추가 1P는 정한 4xx로 거부한다. 실패 전후 계정·Lot·EARN·감사 로그가 동일해야 한다. 한도를 채운 요청은 재전송해도 200이고, 동일 요청 두 건을 최초 조회에서 경합시켜도 201과 200이 한 건씩 나와야 한다.

잔액이 한도에 도달하면 이전 결제 취소 시 복원할 공간도 부족할 수 있다. 적립 한도와 복원 여유분의 관계는 별도 정책 결정으로 기록한다.

## P3-1. 적립과 조회에 적용할 회원 ID 정책을 확인한다

[PointEarnRequest L10](../../../src/main/java/com/paymentlab/ops/api/PointEarnRequest.java#L10) · [OpsPointController](../../../src/main/java/com/paymentlab/ops/api/OpsPointController.java) · [OpsErrorHandler](../../../src/main/java/com/paymentlab/ops/api/OpsErrorHandler.java)

POST는 memberId에 NotNull만 적용하고 GET은 long 경로 변수를 받는다. 현재 0과 음수도 계정 ID로 사용할 수 있다. 설계서에 양수 제한이 명시돼 있지 않으므로 주문·결제의 회원 ID 규칙부터 확인한다.

- 양수 정책을 채택하면 POST 본문과 GET 경로 변수에 일관되게 적용한다. 경로 변수 검증 예외도 운영 API의 ProblemDetail 형식으로 반환한다.
- **검증** — 양수 정책이라면 두 API에 각각 0과 −1을 보내 `400 INVALID_REQUEST`를 확인한다. 거부된 요청은 계정·Lot·EARN·감사 로그를 만들지 않아야 한다. 기존 계약에서 허용하는 값이라면 유지 근거를 남긴다.

## P3-2. 같은 earnRef에 서로 다른 내용이 동시에 들어오는 경우를 검증한다

[OpsPointApiTest](../../../src/test/java/com/paymentlab/ops/api/OpsPointApiTest.java#L184) · [EarnRaceGate](../../../src/test/java/com/paymentlab/support/EarnRaceGate.java) · [OpsPointService](../../../src/main/java/com/paymentlab/ops/application/OpsPointService.java#L37)

기존 테스트는 동일 내용 동시 재생과 다른 내용의 순차 충돌을 확인한다. 두 요청이 모두 최초 조회에서 같은 참조를 찾지 못한 뒤 서로 다른 내용으로 적립을 시도하는 경로도 검증한다.

| 동시 요청 조건 | 기대 결과 |
|---|---|
| 같은 회원·같은 earnRef·다른 금액 | 201과 409 EARN_REF_CONFLICT가 각 1건. 잔액은 성공한 요청 금액과 일치 |
| 서로 다른 신규 회원·같은 earnRef | 201과 409 EARN_REF_CONFLICT가 각 1건. 실패한 회원의 신규 계정까지 롤백 |

두 경우 모두 EarnRaceGate로 최초 조회 경합을 재현하고 어느 요청이 성공할지 미리 가정하지 않는다. 201 응답을 기준으로 Lot·EARN·감사 로그가 각각 1건이고 성공한 회원의 I-04가 성립하는지 확인한다.

## 검증 범위와 완료 기준

기존 리뷰에서 OpsPointApiTest 11건과 PointEarnServiceTest 6건이 통과했다. 위 신규 경계 사례와 전체 회귀 테스트는 당시 실행하지 않았다. 수정 후 다음 명령으로 검증한다.

```bash
./gradlew --offline :test --tests '*OpsPointApiTest' --tests '*PointEarnServiceTest' --rerun-tasks
./gradlew --offline :test --rerun-tasks
```

완료 후 항목별 변경 위치, 채택한 정책과 근거, 테스트 결과, 미반영 사유 및 남은 결정을 보고한다.
