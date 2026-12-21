# Phase 2c Task 3 코드 리뷰 — 라우팅 정책 캐시

2026-12-20 · 533d97f · High 0건, Medium 2건, Low 1건

## Claude Code 작업 요청

[Task 3](../plans/2026-12-20-phase2c-routing.md#L164)과 대조해 타당한 항목을 코드와 테스트에 반영한다. 정책 우선순위, 스냅샷 불변성, 복구 비활성 시 자동 갱신은 유지한다.

## M-1. 승인 시도에서 거부할 정책 버전을 캐시가 채택한다

[RoutePolicyLoader L37](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyLoader.java#L37) · [PaymentAttempt L123](../../../src/main/java/com/paymentlab/payment/domain/PaymentAttempt.java#L123)

V5의 VARCHAR(32) 기본 키에는 공백 문자열을 넣을 수 있다. 공백 버전에 유효한 기본 규칙과 설정된 결제사가 있으면 적재가 성공해 정상 캐시를 덮어쓴다. Task 6에서 이 버전을 연결하면 모든 신규 승인 시도가 authorizeSending의 isBlank 검사에서 실패한다. 현재 PaymentPreparation은 임시 상수를 사용하므로 아직 결제 요청 경로에는 노출되지 않는다.

- 스냅샷 게시 전에 승인 시도와 동일한 버전 조건을 검사한다. 가능하면 검증 규칙을 공유한다.
- 공백 버전과 정상 기본 규칙을 함께 넣어 초기 적재가 거부되고 주기 갱신에서는 직전 정상 스냅샷이 유지되는지 확인한다.

## M-2. 적재 실패 메시지에 DB 입력값과 예외 원문이 노출된다

[RoutePolicyLoader L55](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyLoader.java#L55) · [RoutePolicyCache L49–52](../../../src/main/java/com/paymentlab/gateway/routing/RoutePolicyCache.java#L49)

미설정 결제사 예외에 provider 원문이 포함되고 refresh는 모든 RuntimeException의 getMessage()를 기록한다. 예를 들어 provider에 잘못 입력된 http://bad 값이 기동 예외와 갱신 로그에 남는다. JDBC 예외의 SQL 등도 그대로 기록될 수 있다. 기존 테스트는 ZZ를 넣고 http만 검사해 이 문제를 잡지 못한다.

- 검증 예외에는 버전과 고정된 실패 사유만 담는다. 예상하지 못한 오류는 예외 유형이나 안전한 요약만 기록한다. 현재 유지 중인 버전과 적재에 실패한 버전을 구분한다.
- 미설정 provider와 DB 예외 메시지에 각각 식별 가능한 테스트 문자열을 넣고 기동 검증 예외 및 갱신 로그에 해당 값이 없는지 확인한다.

## L-1. 기동 실패와 주기 갱신 실패 테스트가 실제 진입점을 건너뛴다

[RoutePolicyCacheTest](../../../src/test/java/com/paymentlab/gateway/routing/RoutePolicyCacheTest.java#L66)

startupFailsOn...은 loader.load()만 호출하고 refreshFailureKeepsPreviousSnapshot은 reload()가 던지는 예외만 검사한다. 초기화에서 예외를 삼키거나 refresh의 예외 처리 및 로깅이 사라져도 통과한다.

- 실패하는 로더를 주입한 작은 Spring 컨텍스트에서 캐시 빈 초기화 실패를 검증한다. refresh() 실패 후 참조 유지와 다음 갱신 성공도 확인한다.

## 검증

커밋 공백 검사와 RoutePolicy*Test, PaymentLabApplicationTests 선택 실행 통과. 전체 회귀 테스트는 실행하지 않았다.
