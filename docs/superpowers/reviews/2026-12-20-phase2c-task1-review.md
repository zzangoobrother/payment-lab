# Phase 2c Task 1 코드 리뷰 — Mock B와 테스트 기반

2026-12-20 · dc08d40 · High 0건, Medium 1건, Low 1건

## Claude Code 작업 요청

[Task 1](../plans/2026-12-20-phase2c-routing.md#L43)의 Mock 분리와 초기화 검증을 보강한다. 현재 Compose와 테스트 컨테이너는 A와 B에 서로 다른 DB를 지정하고 있다. 아래 지적은 잘못된 설정으로 회귀했을 때 기존 테스트가 놓치는 경우다.

## M-1. 호출 수만으로는 승인 기록 격리를 검증할 수 없다

[MockGatewayBTest L11–15](../../../src/test/java/com/paymentlab/support/MockGatewayBTest.java#L11) · [AuthorizationStore L169–181](../../../mock-gateway/src/main/java/com/mockpg/AuthorizationStore.java#L169)

authorizeCalls는 프로세스별 AtomicLong이다. B의 DB URL을 A와 같게 바꿔도 B 호출 1건과 A 호출 0건이 성립한다. B 승인 직후 DB에서 집계하는 approvedCount도 B 1건, A 0건인지 검증한다. 추가로 동일 requestId를 다른 금액으로 A에 보내 독립적으로 승인되는지 확인하면 중복 키 격리까지 검증할 수 있다.

## L-1. 초기화 검증이 테스트 실행 순서에 의존한다

[MockGatewayBTest L18–21](../../../src/test/java/com/paymentlab/support/MockGatewayBTest.java#L18) · [IntegrationTest L150–159](../../../src/test/java/com/paymentlab/support/IntegrationTest.java#L150)

bothMocksAreResetBetweenTests는 B 호출 수만 확인한다. 단독 실행하거나 첫 번째로 실행하면 B 리셋이 빠져도 초기값 0으로 통과한다. 한 테스트 안에서 A와 B에 승인을 남기고 공통 초기화 로직을 실행한 뒤 양쪽 authorizeCalls와 approvedCount가 모두 0인지 확인한다. B 리셋을 제거했을 때 단독 실행으로 실패해야 한다.

## 검증 결과

docker compose config -q, git diff HEAD^ HEAD --check, ./gradlew --offline :test --tests '*MockGatewayBTest' --rerun-tasks 통과. 전체 회귀 테스트와 Compose 서비스 기동은 실행하지 않았다.
