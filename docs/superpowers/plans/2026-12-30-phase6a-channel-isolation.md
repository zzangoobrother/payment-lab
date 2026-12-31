# Phase 6a 한계 부하와 매장 결제 격리 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 온라인 결제가 한도를 넘게 몰려도 매장 결제가 전부 승인되게 하고, 같은 앱에서 설정만 바꿔 잰 전후 수치로 증명한다.

**Architecture:** 결제사별 동시 승인 한도(전체 20)는 그대로 두고 그 앞에 온라인 전용 상한(전체 − 매장 몫)을 겹친다. 온라인은 상한 → 전체 순서로 두 자리를 얻고 매장은 전체 한 자리만 얻는다. 측정은 5d의 `bench/payment`에 `channel` 명령을 더해, 먼저 한계를 찾고 그 부하에서 설정을 켜고 끄며 견준다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, Resilience4j 2.4.0(`circuitbreaker`, `bulkhead`), Micrometer, JUnit 6(Spring Boot BOM), AssertJ, Mockito, Testcontainers. 측정 도구는 Python 3 표준 라이브러리, k6 v2.1.0, Docker Compose, Prometheus v3.13.1.

**Spec:** `docs/superpowers/specs/2026-12-30-phase6a-channel-isolation-design.md`(이하 "설계"). 각 Task는 표시한 절을 함께 읽는다.

## Global Constraints

- DB 마이그레이션, 새 실행 의존성, Mock 변경이 없다. 결제사에 보내는 본문과 결제 API의 요청·응답 형식을 바꾸지 않는다.
- 결제사별 전체 동시 승인 한도 20, 응답 제한 2초, 회로 설정, 우회 규칙을 바꾸지 않는다. 취소와 조회는 한도에 걸리지 않는다.
- **순서: 온라인 상한을 먼저 얻고 전체 한도를 얻는다. 돌려줄 때는 전체 한도를 먼저 돌려준다.** 매장 몫이 0이면 온라인 상한을 두지 않는다.
- 설정 이름은 `payment.gateway.resilience.pos-reserved-concurrent-calls`, 코드 기본값은 0이다. `application.yml`에는 Task 4의 "켜는 조건"을 채우기 전에 적지 않는다.
- 거절 사유는 `BULKHEAD_FULL` 그대로다. 새 사유를 만들지 않는다.
- **기존 테스트 수정 원칙:** `AuthorizationRequest`와 `ResilienceProperties`의 생성자 인자를 맞추는 것만 허용한다. 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 기존 측정 명령(`load`, `soak`, `recover`, `single`, `restart`, `backlog`, `slow`, `audit`)의 동작과 판정을 바꾸지 않는다. 기존 파이썬 테스트는 고치지 않고 통과해야 한다(도우미 `MeasurementTest.measure()`를 새 테스트에 맞게 넓히는 것은 예외. 기존 테스트의 단언은 그대로다).
- 측정 코드는 `src/main`에 넣지 않는다. 측정하는 동안 Gradle 빌드나 테스트를 돌리지 않는다. 개발용 compose를 건드리지 않는다.
- 측정값, 계산값, 추정을 구분해 적는다. 목표를 채우지 못하면 조건이나 목표를 바꾸지 말고 수치와 함께 보고한다.
- 로그에는 결제사 이름, ID, 건수, 예외 클래스 이름만 남긴다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로, Task 1의 끝과 (설정을 켰다면) Task 4에서 전체를 한 번 돌린다. 두 모듈은 한 명령에서 나란히 돌린다.

  ```bash
  # <scratchpad>/heap.init.gradle.kts : allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
  caffeinate -is ./gradlew --offline --parallel -I <scratchpad>/heap.init.gradle.kts :mock-gateway:test --rerun :test --rerun
  ```

  약 7분 걸리므로 백그라운드로 돌린다. 실행 뒤 두 모듈의 `build/test-results/test/*.xml`에서 `tests`·`failures`·`errors`·`skipped`를 합해 적는다. 알려진 간헐 실패(`OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`)는 그 테스트만 다시 돌려 확인하고 보고에 적는다.
- 주석·커밋·문서는 한국어, 이름은 영어. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`을 붙인다. 작업은 `feature/phase6a-channel-isolation` 브랜치에서 한다.

## Review Focus

설계가 직접 묻지 않지만 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 설정 이름을 잘못 적어 매장 몫이 조용히 0으로 남음: 측정 도구가 부하를 걸기 전에 알아채고 멈춘다. (Task 2)
2. 매장이 전체 자리를 다 쓴 상태에서 온라인이 계속 들어옴: 온라인 상한의 자리가 새지 않고, 매장이 끝나면 온라인이 다시 나간다. (Task 1)
3. 온라인 자리를 얻은 직후 스레드가 인터럽트됨: 얻은 온라인 자리와 회로 허가를 돌려주고 포화로 보지 않는다. (Task 1)
4. 승인 요청에 채널이 빠짐: 온라인이 상한을 조용히 피하지 않고 요청 객체를 만들 때 실패한다. (Task 1)
5. 미리 넣은 주문보다 많은 부하를 요청함: 없는 주문의 404가 한도 실패에 섞이지 않게 도구가 시작 전에 거부한다. (Task 2)

## File Structure

앱 경로는 `src/main/java/com/paymentlab/`, 테스트는 `src/test/java/com/paymentlab/`이다.

| 파일 | 책임 | Task |
|---|---|---|
| `gateway/port/AuthorizationRequest.java` | 채널을 들고 있다 | 1 |
| `gateway/routing/ResilienceProperties.java` | 매장 몫 설정과 검증 | 1 |
| `gateway/routing/ProviderCircuits.java` | 결제사별 온라인 상한을 만든다 | 1 |
| `gateway/adapter/ResilientPaymentGateway.java` | 두 한도를 순서대로 얻고 돌려준다 | 1 |
| `gateway/routing/ProviderCircuitMeters.java`, `monitoring/grafana/dashboards/payment-lab.json` | 온라인 상한의 남은 자리 | 1 |
| `payment/application/PaymentPreparation.java`, `PaymentService.java` | 채널을 넣고 우회에 이어 준다 | 1 |
| `gateway/adapter/ChannelLimitTest.java`, `payment/ChannelIsolationTest.java` (새 테스트) | 한도의 불변식, API로 본 흐름 | 1 |
| `bench/payment/channel.py` (새) | `channel` 명령: 부하, 채널별 집계, 한도 실패, 커넥션 획득 시간, 유효 판정 | 2 |
| `bench/payment/load.js`, `bench.py`, `environment.py`, `measure.py`, `test_bench.py`, `README.md` | 매장 시나리오, 명령 등록, 매장 주문, 설정 전달, 요약, 사용법 | 2 |
| `docs/performance/phase6a-channel-isolation.md` (새) | 조건과 결과 | 3 |
| `application.yml`(조건부), `docs/adr/0011-reserve-slots-for-pos.md` (새), `docs/adr/README.md`, `docs/adr/0005-*.md`, `docs/spec/decisions.md`, `docs/operations.md`, `README.md`, `docs/test-report.md` | 결정과 안내 | 4 |

---

### Task 1: 매장 몫을 남기는 승인 한도

설계 5장 전체.

**Files:**
- Modify: 위 표에서 Task 1인 앱 파일과 대시보드
- Modify(생성자 인자만): `gateway/adapter/ResilientPaymentGatewayTest.java:35,47,269`, `MeteredGatewayTest.java:48,186`, `HttpPaymentGatewayTest.java:73,512`, `gateway/port/AuthorizationRequestTest.java:13`, `gateway/routing/ResiliencePropertiesTest.java:12,20`, `ProviderCircuitMetersTest.java:29`
- Test: `gateway/adapter/ChannelLimitTest.java`(새), `payment/ChannelIsolationTest.java`(새), `ResiliencePropertiesTest`, `ProviderCircuitMetersTest`, `HttpPaymentGatewayTest`, `AuthorizationRequestTest`에 추가

**Interfaces:**
- Produces:
  - `record AuthorizationRequest(String provider, String merchantRequestId, Money amount, String authToken, Instant requestedAt, Channel channel)`. `channel`이 null이면 `NullPointerException`. 다른 필드의 검증은 더하지 않는다. `toString`에 채널을 넣는다.
  - `ResilienceProperties`의 일곱째 구성 요소 `@DefaultValue("0") int posReservedConcurrentCalls`.
  - `ProviderCircuits.bulkhead(String): Bulkhead`는 뜻이 그대로다(전체 한도). `ProviderCircuits.onlineLimit(String): Optional<Bulkhead>`를 더한다. 매장 몫이 0이면 비어 있고, 아니면 크기가 `bulkheadMaxConcurrentCalls − posReservedConcurrentCalls`이며 대기 시간은 0이다. 설정에 없는 결제사는 `bulkhead()`처럼 `IllegalStateException`이다.
  - 지표 `payment.gateway.bulkhead.online.available{provider}`(Prometheus 이름 `payment_gateway_bulkhead_online_available`). Task 2가 읽는다.

- [ ] **Step 1: 컴파일되는 뼈대를 만든다.** 두 record에 구성 요소를 더하고, `onlineLimit`은 빈 `Optional`을 돌려주게 두고, 위 목록의 생성자 호출을 맞춘다. 첫 승인은 `command.channel()`, 우회 승인은 앞 요청의 `request.channel()`을 넘긴다. 기존 테스트의 요청은 `Channel.ONLINE`, 매장 몫은 0으로 맞춘다.

Run: `./gradlew --offline :test --tests '*ResilientPaymentGatewayTest' --tests '*MeteredGatewayTest' --tests '*HttpPaymentGatewayTest' --tests '*ProviderCircuitMetersTest' --tests '*ResiliencePropertiesTest' --tests '*AuthorizationRequestTest'`
Expected: 모두 통과

- [ ] **Step 2: 실패하는 단위 테스트를 쓴다.** `ChannelLimitTest`는 `ResilientPaymentGatewayTest`처럼 가짜 delegate를 쓴다(그 클래스의 `FakeGateway`는 같은 패키지에서 쓸 수 있다). 결제사 A·B, 전체 20, 매장 몫 4로 만들고, `online`·`pos`는 결제사 A로 가는 채널별 요청이다.

```java
@Test
void onlineStopsAtItsLimitAndPosStillGoesOut() {
    occupyOnline(16); // onlineLimit("A")와 bulkhead("A")를 함께 16번 얻는다
    assertThat(gateway.authorize(online)).isEqualTo(FULL); // NotSent(BULKHEAD_FULL)
    assertThat(gateway.authorize(pos)).isInstanceOf(GatewayResult.Approved.class);
    assertThat(availableTotal()).isEqualTo(4);
}

/** 온라인이 전체 자리를 먼저 쥐면 그 순간 매장이 거절된다. 상한에 걸린 온라인은 전체 한도를 건드리지 않아야 한다. */
@Test
void rejectedOnlineNeverTouchesTheTotalLimit() {
    occupyOnline(16);
    List<String> events = recordEvents(); // 두 Bulkhead의 permitted·rejected·finished를 일어난 순서로 적는다
    gateway.authorize(online);
    assertThat(events).containsExactly("online-rejected");
}

@Test
void onlineTakesItsLimitFirstAndReturnsTheTotalFirst() {
    List<String> events = recordEvents();
    gateway.authorize(online);
    assertThat(events).containsExactly("online-permitted", "total-permitted", "total-finished", "online-finished");
}

@Test
void posUsesOnlyTheTotalLimit() {
    List<String> events = recordEvents();
    gateway.authorize(pos);
    assertThat(events).containsExactly("total-permitted", "total-finished");
}

@Test
void posMayUseEverySlotAndOnlineLeaksNothingWhileItWaits() {
    List<Runnable> releases = occupyTotal(20);
    assertThat(gateway.authorize(pos)).isEqualTo(FULL);
    for (int i = 0; i < 30; i++) {
        assertThat(gateway.authorize(online)).isEqualTo(FULL);
    }
    assertThat(availableOnline()).isEqualTo(16);
    releases.forEach(Runnable::run);
    assertThat(gateway.authorize(online)).isInstanceOf(GatewayResult.Approved.class);
}

@Test
void permitsComeBackAfterEveryKindOfEnd() {
    // delegate가 Approved, Declined, Unknown, NotSent(CONNECT_FAILED)를 돌려주고 예외를 던지는 다섯 경우를 차례로
    // 회로가 열리지 않게 경우마다 resetAll()을 부른다
    assertThat(availableOnline()).isEqualTo(16);
    assertThat(availableTotal()).isEqualTo(20);
}

@Test
void interruptAfterTheOnlinePermitReturnsItAndIsNotSaturation() {
    // HALF_OPEN에서, onlineLimit("A").getEventPublisher().onCallPermitted(e -> Thread.currentThread().interrupt())
    // 별도 스레드에서 online을 보낸다
    assertThat(thrown).isInstanceOf(ProviderCallInterruptedException.class);
    assertThat(interruptedAfter).isTrue();
    assertThat(availableOnline()).isEqualTo(16);
    assertHalfOpenPermitsLeft(3);
}

/** 온라인 상한을 얻는 순간 이미 인터럽트돼 있던 경우. 상한의 실패를 무조건 포화로 보는 구현이면 실패한다. */
@Test
void interruptBeforeTheOnlinePermitIsNotSaturation() {
    // HALF_OPEN에서, 별도 스레드가 자신을 인터럽트한 뒤 online을 보낸다
    assertThat(thrown).isInstanceOf(ProviderCallInterruptedException.class);
    assertThat(interruptedAfter).isTrue();
    assertThat(delegate.authorizeCalls.get()).isZero();
    assertThat(availableOnline()).isEqualTo(16);
    assertThat(availableTotal()).isEqualTo(20);
    assertHalfOpenPermitsLeft(3);
}

@Test
void rejectionByEitherLimitReturnsTheCircuitPermission() {
    // HALF_OPEN에서 (1) 온라인 상한만 찬 경우 (2) 전체 한도만 찬 경우 각각 online을 5번 보낸다
    assertHalfOpenPermitsLeft(3);
    assertThat(delegate.authorizeCalls.get()).isZero();
}

@Test
void mixedConcurrentCallsNeverExceedTheLimits() throws Exception {
    // delegate가 1ms 머물며 채널별로 동시에 들어온 수의 최댓값을 적는다. 온라인 40개, 매장 10개 스레드가 각각 200번 보낸다
    assertThat(maxOnline).isLessThanOrEqualTo(16);
    assertThat(maxTotal).isLessThanOrEqualTo(20);
    assertThat(availableOnline()).isEqualTo(16);
    assertThat(availableTotal()).isEqualTo(20);
}

@Test
void withoutReservationThereIsNoOnlineLimit() {
    ProviderCircuits circuits = circuits(20, 0);
    assertThat(circuits.onlineLimit("A")).isEmpty();
    // 전체를 19까지 채워도 online이 나가고, 20이면 FULL이다
}
```

나머지 테스트:

| 클래스 | 테스트 | 단언 |
|---|---|---|
| `ResiliencePropertiesTest` | `posReservedOutOfRangeIsRejected` | 전체 20에서 −1, 20, 21이 `IllegalArgumentException`이고 메시지에 `payment.gateway.resilience.pos-reserved-concurrent-calls`가 있다. 0과 19는 만들어진다 |
| `ResiliencePropertiesTest` | `misconfiguredReservationFailsStartup` | `ApplicationContextRunner`에 `@EnableConfigurationProperties(ResilienceProperties.class)`만 올리고 실제 설정 키로 −1, 20, 21을 주면 컨텍스트가 뜨지 않는다. `4`를 주면 뜨고 값이 4다. 키가 없으면 0이다 |
| `ProviderCircuitMetersTest` | `onlineGaugeFollowsTheOnlineLimit` | 전체 5·매장 몫 2에서 3 → 온라인 자리를 얻으면 2 → 돌려주면 3 |
| `ProviderCircuitMetersTest` | `onlineGaugeEqualsTheTotalWithoutReservation` | 매장 몫 0에서 전체 자리를 하나 얻으면 두 게이지가 모두 4 |
| `HttpPaymentGatewayTest` | `channelIsNotSentToTheProvider` | 승인 요청 본문에 `channel` 필드 자체가 없다(`jsonPath("$.channel").doesNotHaveJsonPath()`. `doesNotExist()`는 값이 null이어도 통과하므로 쓰지 않는다) |
| `AuthorizationRequestTest` | `channelIsRequired` | 채널이 null이면 `NullPointerException` |

- [ ] **Step 3: 실패를 확인한다.**

Run: `./gradlew --offline :test --tests '*ChannelLimitTest' --tests '*ResiliencePropertiesTest' --tests '*ProviderCircuitMetersTest' --tests '*HttpPaymentGatewayTest' --tests '*AuthorizationRequestTest'`
Expected: `ChannelLimitTest`의 온라인 상한 테스트, 설정 검증, 새 게이지 테스트가 실패한다. `channelIsNotSentToTheProvider`, `withoutReservationThereIsNoOnlineLimit`, `posUsesOnlyTheTotalLimit`은 지금도 지켜지는 것을 고정하므로 처음부터 통과할 수 있다.

- [ ] **Step 4: 구현한다.** `ResilientPaymentGateway.authorize`는 회로 허가 → (온라인이고 상한이 있으면) 온라인 상한 → 전체 한도 순서로 얻는다. 거절되면 그때까지 얻은 것을 거꾸로 돌려주고, 인터럽트면 지금처럼 `ProviderCallInterruptedException`을 던진다. 호출한 뒤에는 `finally`에서 전체 한도, 온라인 상한 순서로 `onComplete()`를 부른다. 회로에는 지금처럼 결과만 기록한다. 게이지는 온라인 상한이 있으면 그 남은 자리, 없으면 전체의 남은 자리다. 클래스와 설정의 주석에 5.1의 순서와 까닭을 적는다.

- [ ] **Step 5: 통과를 확인한다.** Step 3의 명령에 `--tests '*ResilientPaymentGatewayTest' --tests '*MeteredGatewayTest'`를 더한다. Expected: 모두 통과. 이어서 두 한도를 얻는 순서를 일부러 뒤집어 `rejectedOnlineNeverTouchesTheTotalLimit`이 실패하는 것을 보고 되돌린다.

- [ ] **Step 6: API로 본 테스트를 쓴다.** `ChannelIsolationTest extends RecoveryScenarios`, `@TestPropertySource(properties = "payment.gateway.resilience.pos-reserved-concurrent-calls=4")`. 정책은 `Rule.of("*", "*", "A", "B")`, 요청은 `PaymentOwnershipTest`처럼 MockMvc로 `/v1/payments`에 보내고 신원은 `TestCallers.MEMBER`와 `TestCallers.terminal("T-01")`이다. 끝나면 점유한 자리, 정책, 회로를 되돌린다.

| 테스트 | 준비 | 단언 |
|---|---|---|
| `posIsPaidWhileOnlineIsFull` | A와 B에서 각각 온라인 자리 16개(상한과 전체를 함께)를 점유 | 온라인 결제는 201 `FAILED`, 시도 2건이 모두 `NOT_SENT`·`BULKHEAD_FULL`이고 Mock 호출 0. 매장 결제는 201 `PAID`, 시도 1건, 결제사 A, Mock A 승인 1건 |
| `failoverKeepsTheChannelLimit` | A의 전체 20개를 점유하고, B에서 온라인 자리 16개를 점유 | 온라인 결제는 201 `FAILED`(B에서도 `BULKHEAD_FULL`). 매장 결제는 201 `PAID`, 시도 2건(A `BULKHEAD_FULL`, B `SUCCEEDED`) |

Run: `./gradlew --offline :test --tests '*ChannelIsolationTest' --tests '*PaymentFailoverTest' --tests '*PaymentFailoverDisabledTest'`
Expected: 모두 통과. `PaymentService`의 우회 요청에 채널을 `Channel.POS`로 고정해 보면 `failoverKeepsTheChannelLimit`이 실패하는 것을 보고 되돌린다.

- [ ] **Step 7: 대시보드에 온라인 계열을 더한다.** "Bulkhead 남은 자리" 패널(id 16)에 `refId` `B`, 식 `payment_gateway_bulkhead_online_available{provider=~"$provider"}`, 범례 `{{instance}} {{provider}} 온라인`. 알림 규칙은 바꾸지 않는다.

Run: `./gradlew --offline :test --tests '*MonitoringNamesTest' --tests '*AlertRulesTest' --tests '*MetricsEndpointTest'`
Expected: 모두 통과

- [ ] **Step 8: 전체 테스트를 돌리고 커밋한다.** 합계를 보고에 적는다.

```bash
git add src monitoring && git commit -m "feat: 매장 몫을 남기도록 온라인 승인에 상한을 둔다"
```

---

### Task 2: 채널별 부하를 재는 `channel` 명령

설계 6.1. 앱 코드는 바꾸지 않는다.

**Files:**
- Create: `bench/payment/channel.py`
- Modify: `bench/payment/load.js`, `bench.py`, `environment.py`, `measure.py`, `test_bench.py`(추가만), `README.md`

**Interfaces:**
- Consumes: Task 1의 설정 이름과 지표 `payment_gateway_bulkhead_online_available`.
- Produces: Task 3이 쓰는 명령과 결과.

```text
bench.py channel --jar <jar> --label <이름> --online 100|200|300|400|500 --pos 0|5 --reserved 0|4 [--warm 15] [--seconds 120]
```

`work/results/<label>.json`에는 기존 항목(`passed`, `verdict`, `audit`, `alerts` 등)에 더해 다음을 담는다.

| 키 | 내용 |
|---|---|
| `load.online`, `load.pos` | 채널별 `started`, `responses`, `p50`, `p95`, `p99`, `max`. `pos`는 `--pos 0`이면 null |
| `load.dropped`, `load.k6_exit_code`, `load.interrupted` | 두 채널을 합한 부하의 상태 |
| `limit_failures.<채널>` | `failed`, `limited`(한도 실패), `other_failed`, `limited_ratio`(= `limited` ÷ `started`), `failover_paid`(한 번 이상 `BULKHEAD_FULL`을 겪고 `PAID`), `rejected_by_provider`(`{"A": n, "B": n}`, 본 구간의 `BULKHEAD_FULL` 시도 수) |
| `connection_acquire_p95_ms`, `connection_pending_max`, `connection_window` | 본 구간의 커넥션 획득 시간 p95, 15초 표본의 대기 최댓값(참고), 버킷을 실제로 읽은 두 시각 |
| `reserved` | 매장 몫 |

맨 위의 `passed`가 설계의 "유효"다. `PAID`가 아닌 응답과 켜진 알림은 `passed`를 바꾸지 않는다.

정한 값:

| 항목 | 값 |
|---|---|
| 온라인 요청 | 지금의 `load.js` 그대로. 주문 `B-<n>`, 본 구간은 100000부터 |
| 매장 요청 | 주문 `P-<n>`, 예열은 0부터, 본 구간은 10000부터. `channel` `POS`, `X-Client-Token: bench-pos`, `X-Terminal-Id: T-1`, 멱등 키 `bench-pos-<n>`. 금액과 토큰은 온라인과 같다 |
| 매장 주문 | `payment_lab.orders`에 `POS` 20,000건, 회원 1, 10,000원. `channel` 명령에서만 넣는다 |
| k6 지표 | 매장은 `pos_resp_<코드>_<상태>`, `pos_paid_ms`, `pos_started`. 온라인의 이름은 바꾸지 않는다. `POS_RATE`가 없거나 0이면 매장 시나리오와 지표를 만들지 않는다 |

- [ ] **Step 1: 실패하는 단위 테스트를 쓴다.** 기존 테스트는 고치지 않는다.

```python
class ChannelTest(unittest.TestCase):
    ONLINE = {'started': 10, 'responses': {'201:PAID': 8, '201:FAILED': 2}, 'p95': 120.0}
    POS = {'started': 5, 'responses': {'201:PAID': 5}, 'p95': 110.0}
    CLEAN = {'dropped': 0, 'k6_exit_code': 0, 'interrupted': False}

    def problem(self, online=None, pos=None, load=None, failed=None):
        return channel.problem({**self.CLEAN, **(load or {}), 'online': {**self.ONLINE, **(online or {})},
                                'pos': None if pos is False else {**self.POS, **(pos or {})}},
                               failed or {'ONLINE': 2, 'POS': 0})

    def test_failed_payments_do_not_invalidate_the_run(self):
        self.assertIsNone(self.problem())
        self.assertIsNone(self.problem(pos=False, failed={'ONLINE': 2}))

    def test_problems_of_either_channel_invalidate_the_run(self):
        self.assertIn('버려진', self.problem(load={'dropped': 1}))
        self.assertIn('비정상', self.problem(load={'k6_exit_code': 99}))
        self.assertIn('끝나지 않은', self.problem(online={'started': 11}))
        self.assertIn('끝나지 않은', self.problem(pos={'started': 6}))
        self.assertIn('응답이 없', self.problem(pos={'started': 0, 'responses': {}}))
        self.assertIn('FAILED', self.problem(failed={'ONLINE': 3, 'POS': 0}))
        self.assertIn('FAILED', self.problem(failed={'ONLINE': 2, 'POS': 1}))

    def test_only_payments_whose_every_attempt_hit_the_limit_are_limit_failures(self):
        # (채널, 결제 상태, 시도 수, BULKHEAD_FULL 시도 수, 결제 수)
        rows = [('ONLINE', 'PAID', 1, 0, 90), ('ONLINE', 'PAID', 2, 1, 4), ('ONLINE', 'FAILED', 2, 2, 5),
                ('ONLINE', 'FAILED', 2, 1, 1), ('POS', 'FAILED', 0, 0, 1)]
        # (채널, 결제사, BULKHEAD_FULL 시도 수)
        rejected = [('ONLINE', 'A', 10), ('ONLINE', 'B', 5)]
        counts = channel.limit_failures(rows, rejected, {'ONLINE': 100, 'POS': 10})
        self.assertEqual({'failed': 6, 'limited': 5, 'other_failed': 1, 'limited_ratio': 0.05, 'failover_paid': 4,
                          'rejected_by_provider': {'A': 10, 'B': 5}}, counts['ONLINE'])
        self.assertEqual({'failed': 1, 'limited': 0, 'other_failed': 1, 'limited_ratio': 0.0, 'failover_paid': 0,
                          'rejected_by_provider': {'A': 0, 'B': 0}}, counts['POS'])

    def test_acquire_p95_uses_only_what_the_window_added(self):
        before = {0.01: 1000.0, 0.1: 1000.0, float('inf'): 1000.0}
        after = {0.01: 1090.0, 0.1: 1100.0, float('inf'): 1100.0}
        # 늘어난 100건의 95번째는 0.01~0.1초 구간의 절반 지점이다
        self.assertAlmostEqual(55.0, channel.added_percentile_ms(before, after, 0.95))
        self.assertIsNone(channel.added_percentile_ms(before, before, 0.95))

    def test_buckets_and_gauges_are_read_from_the_scrape(self):
        text = ('hikaricp_connections_acquire_seconds_bucket{pool="HikariPool-1",le="0.01"} 3\n'
                'hikaricp_connections_acquire_seconds_bucket{pool="HikariPool-1",le="+Inf"} 4\n'
                'payment_gateway_bulkhead_online_available{provider="A"} 16.0\n')
        self.assertEqual({0.01: 3.0, float('inf'): 4.0},
                         channel.buckets(text, 'hikaricp_connections_acquire_seconds'))
        self.assertEqual({'A': 16.0}, channel.gauges(text, 'payment_gateway_bulkhead_online_available', 'provider'))

    def test_a_reservation_that_did_not_take_effect_stops_the_run(self):
        channel.require_reserved({'A': 16.0, 'B': 16.0}, 4)
        channel.require_reserved({'A': 20.0, 'B': 20.0}, 0)
        for seen in ({'A': 20.0, 'B': 20.0}, {'A': 16.0}, {}):
            with self.assertRaises(SystemExit):
                channel.require_reserved(seen, 4)

    def test_more_load_than_seeded_orders_is_rejected(self):
        for extra in (['--seconds', '201'], ['--warm', '201']):
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                bench.parse(['channel', '--jar', 'x', '--label', 'x', '--online', '500', '--pos', '5',
                             '--reserved', '0', *extra])
```

`MeasurementTest`의 도우미를 쓰는 테스트를 새 클래스 `ChannelMeasurementTest(MeasurementTest)`로 두지 말고(기존 테스트가 두 번 돈다) 같은 클래스에 메서드로 더한다. 도우미 `measure()`에는 `channel`의 인자를 붙이고, `seed_pos_orders`도 다른 준비 함수처럼 바꿔 끼우고, `App`과 `Proxy`를 만든 인자를 `calls`에서 볼 수 있게 한다. 돌려주는 값의 모양은 그대로 둔다.

| 테스트 | 단언 |
|---|---|
| `test_a_firing_alert_does_not_fail_the_channel_run` | `CircuitOpened`가 `firing`이어도 `passed`는 true이고 `failed_reason`이 없다 |
| `test_missing_scrapes_or_a_failed_audit_invalidate_the_channel_run` | `up=1`, `audited=False`, `drained=False` 각각에서 `passed`와 `verdict.valid`가 모두 false다 |
| `test_the_channel_run_bypasses_the_proxy_and_passes_the_reservation` | `faults.Proxy`를 만들지 않고, `App`이 `--payment.gateway.resilience.pos-reserved-concurrent-calls=4`를 받는다 |

- [ ] **Step 2: 실패를 확인한다.** 파일 위의 `import channel`이 모듈 전체를 막지 않게 `NotImplementedError`를 던지는 함수만 있는 `channel.py`를 먼저 둔다. Run: `cd bench/payment && python3 -m unittest`(파이프로 자르지 않고 종료 코드를 본다). Expected: 새 테스트만 실패하고 기존 61건은 통과한다.

- [ ] **Step 3: 구현한다.**

  - `channel.py`의 함수: `problem(load, failed) -> str | None`, `limit_failures(rows, rejected, started) -> dict`, `buckets(text, name) -> {le: 누적 수}`, `gauges(text, name, label) -> dict`, `added_percentile_ms(before, after, ratio) -> float | None`(Prometheus의 `histogram_quantile`처럼 구간 안을 직선으로 보고, 마지막 구간이면 가장 큰 유한 경계를 쓴다), `require_reserved(seen, reserved)`(A와 B가 모두 `20 − reserved`가 아니면 `SystemExit`), `run(args, app, proxy)`.
  - `run`의 순서: 관리 포트의 `/actuator/prometheus`를 읽어 `require_reserved` → k6 시작 → **본 구간의 첫 요청**과 그로부터 `--seconds`가 지난 때에 획득 시간 버킷을 읽음 → 부하가 끝난 직후 DB에서 본 구간의 결제를 집계 → 판정. `(결과, 판정, None)`을 돌려준다. 판정은 `{'valid': …, 'passed': …, 'invalid_reason': …}`이고 두 값이 같다.
  - 본 구간의 시작은 k6 프로세스를 띄운 시각으로 어림하지 않는다. VU를 미리 만드는 시간이 섞이기 때문이다. `load.js`가 본 구간의 첫 반복에서 콘솔에 표시를 남기고(환경 변수 `MARK`가 있을 때만) `run`이 그 표시를 보고 읽는다. 어느 쪽이든 정한 때보다 2초 넘게 늦게 읽었으면 `connection_acquire_p95_ms`를 null로 둔다.
  - 집계 SQL은 결제마다 시도 수와 `BULKHEAD_FULL` 시도 수를 센 뒤 `(채널, 상태, 시도 수, 한도 시도 수)`로 묶어 센다. 본 구간은 주문 번호로 가른다(온라인 `B-` 100000 이상, 매장 `P-` 10000 이상). 시도가 없는 결제도 빠지지 않게 `LEFT JOIN`으로 센다. 결제사별 `BULKHEAD_FULL` 시도 수는 결제사를 잃지 않게 `(채널, 결제사)`로 묶는 조회를 따로 둔다.
  - `bench.py`: 프록시를 거치지 않는 명령과 정상 부하로 판정하는 명령을 두 상수로 나눈다. 앞은 `load`, `soak`, `channel`, 뒤는 `load`, `soak`이다. 수집 부족으로 무효로 하는 것은 앞의 기준, 알림으로 불합격하는 것은 뒤의 기준이다. `channel`은 검산이나 남은 복구가 실패하면 `verdict.valid`도 false로 적는다. `parse(argv)`를 두어 온라인·매장 요청 수가 미리 넣은 주문을 넘으면 `parser.error`로 끝낸다(온라인: 예열과 본 구간 각각 100,000건, 매장: 각각 10,000건).
  - `environment.py`: `seed_pos_orders()`, `App(jar, log, a_url, options=())`(실행 인자를 덧붙인다), `Load(..., pos_rate=0)`. `measure.load_summary(summary, prefix='')`로 매장 지표를 읽는다. 기본값이면 지금과 같다.

- [ ] **Step 4: 통과를 확인한다.** Run: `cd bench/payment && python3 -m unittest`. Expected: 종료 코드 0, 기존 61건과 새 테스트가 모두 통과한다.

- [ ] **Step 5: 실제로 짧게 돌려 본다.** jar를 만들고 커밋을 옆에 적는다. 측정 도구의 잠금과 포트를 다른 측정이 쓰고 있지 않은지 먼저 본다.

```bash
./gradlew --offline bootJar :mock-gateway:bootJar && mkdir -p bench/payment/work
cp build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/6a.jar && git rev-parse HEAD > bench/payment/work/6a.jar.commit
B=bench/payment/bench.py; J=bench/payment/work/6a.jar
python3 $B up
python3 $B channel --jar $J --label smoke-6a --online 100 --pos 5 --reserved 4 --warm 5 --seconds 20
python3 $B load --jar $J --label smoke-load --rps 10 --warm 5 --seconds 20
```

Expected: 둘 다 종료 코드 0. `smoke-6a.json`에서 `load.pos.responses`가 `{"201:PAID": 100}`(±1), `reserved`가 4, `connection_acquire_p95_ms`가 숫자다. `drained`와 검산이 통과다.

- [ ] **Step 6: README에 명령, 인자, 결과 항목, 유효의 뜻을 적고 커밋한다.**

```bash
git add bench/payment && git commit -m "feat: 온라인과 매장을 섞어 재는 channel 명령을 더한다"
```

---

### Task 3: 한계를 찾고 전후를 잰다

설계 6.2~6.5. 이 Task는 컨트롤러가 직접 한다. 측정은 한 번에 하나만 돌리고, 도는 동안 빌드와 테스트를 하지 않는다.

**무효인 회차(두 단계 공통):** `passed`가 false면 까닭을 적고 같은 조건을 라벨에 `-r2`를 붙여 한 번 다시 잰다. 같은 라벨로 다시 재면 앞 결과가 지워지므로 쓰지 않는다. 다시 무효면 멈추고 보고한다. 예외는 하나다. 1단계에서 두 번 모두 **버려진 요청** 때문에 무효면 설계 6.2에 따라 그 단계부터 쓰지 않고, 더 높은 단계는 재지 않는다.

**멈출 때도 남길 것은 남긴다:** 어느 Step에서 멈추든 그때까지의 수치와 까닭으로 결과 문서를 쓰고(Step 6), `bench.py down`으로 정리한 뒤(Step 7) 사용자에게 보고한다. 답을 받아 이어 갈 때 다시 띄운다.

**Files:**
- Create: `docs/performance/phase6a-channel-isolation.md`

**Interfaces:**
- Consumes: Task 2의 `channel` 명령과 결과 JSON.
- Produces: 설계 6.4의 다섯 판정(기준선, 과부하 확인, 재현, 목표, 회귀 없음)의 참·거짓. Task 4가 쓴다.

- [ ] **Step 1: 환경을 확인한다.** 전원 연결(`pmset -g batt`), 다른 무거운 프로그램 없음, 앱 코드가 `6a.jar.commit`과 같음(`git diff --quiet $(cat bench/payment/work/6a.jar.commit) -- src`), `bench/payment`에 커밋하지 않은 변경 없음.

- [ ] **Step 2: 1단계를 잰다.** 온라인 100, 200, 300, 400, 500을 차례로 한 번씩, `--pos 0 --reserved 0 --label s1-<온라인>`. 100건은 결과를 보고 나서 다음으로 간다. 합쳐서 약 16분이므로 백그라운드로 돌린다.

- [ ] **Step 3: 갈림길을 정한다.** 설계 6.3의 표를 위에서부터 보고 처음 맞는 줄을 따른다. 다음 셋을 따로 정한다.
  - **막히기 시작한 단계**(설계 6.2): 201 `PAID`가 아닌 응답이 하나라도 있거나 `load.online.p95`가 500ms를 넘는 첫 단계. `limited_ratio`만 보면 다른 까닭의 실패를 놓치므로 `load.online.responses`를 함께 본다.
  - **무엇이 막혔나**: `limited`가 1 이상이면 승인 한도, `connection_acquire_p95_ms`가 100을 넘으면 커넥션 풀이 병목 후보. 둘 다면 둘 다, 어느 쪽도 아니면 "모른다"고 적는다. 값이 null이면 "재지 못했다"고 적는다.
  - **과부하 단계**(설계 6.3): `limited_ratio`가 0.05 이상인 가장 낮은 단계.

  멈추는 줄이면 답을 받을 때까지 Step 4로 가지 않는다.

- [ ] **Step 4: 2단계를 잰다.** `X`는 과부하 단계다. 모두 `--pos 5`다. 이 순서로 12회, 약 39분이다. 묶음 하나가 끝날 때마다 유효한지 본다. 무효인 것은 12회를 마친 뒤에 다시 잰다. **다시 잴 때도 바로 앞에 돈 측정과 조건이 같으면 안 된다.** 순서를 바꿔도 피할 수 없으면 사이에 다른 조건을 한 번 돌리고, 그 회차는 판정에 쓰지 않는 사이 회차라고 적는다. 조건마다 유효한 3회가 모인 뒤에 Step 5로 간다.

| 묶음 | 순서 (온라인, 매장 몫) |
|---|---|
| 1 | 100·0 → 100·4 → X·0 → X·4 |
| 2 | 100·4 → 100·0 → X·4 → X·0 |
| 3 | 100·0 → 100·4 → X·0 → X·4 |

라벨은 `s2-<묶음>-<온라인>-<매장 몫>`이다.

- [ ] **Step 5: 다섯 판정을 낸다.** 결과 JSON에서 스크립트로 값을 뽑아(손으로 옮기지 않는다) 설계 6.4의 문장마다 참·거짓과 근거 수치를 적는다. 기준선이 거짓이면 전후를 견주지 않는다. 나머지 넷은 "판정하지 않음"으로 적고 Step 6·7과 Task 4(켜지 않는 쪽)까지 마친 뒤 보고한다. 다른 판정은 거짓이어도 그대로 적고 넘어간다.

- [ ] **Step 6: 결과 문서를 쓴다.** 기준선이 거짓이거나 2단계 전에 멈췄으면 잰 회차의 수치와 비교하지 않은 까닭만 적고, 전후 비교와 대가의 자리에는 "비교하지 않음"이라고 적는다. 5d 결과 문서의 형식을 따른다: 결론과 판정 표, 조건(기계, Docker, MySQL, 힙, jar와 도구의 커밋, 전원), 1단계 표(응답 코드·상태별 건수 포함)와 Step 3의 세 가지, 2단계의 회차별 표(채널별 응답, 한도 실패, p50·p95·p99·최대, 우회 뒤 승인), 대가(온라인 `PAID` 건수의 차이. 늘었으면 늘었다고 적는다), 커넥션과 알림, 버린 회차와 까닭, 한계(설계 9장), 다시 재는 방법. 첫머리에 노트북 한 대의 값이며 운영 성능이 아니라고 적는다. 계산값(초당 약 400건)과 실측을 나란히 적고 다르면 다르다고 적는다.

- [ ] **Step 7: 정리하고 커밋한다.** `python3 bench/payment/bench.py down`. 결과 JSON은 `work/`에 남긴다(커밋하지 않는다).

```bash
git add docs/performance && git commit -m "docs: 한계 부하와 매장 결제 격리 측정 결과"
```

---

### Task 4: 설정을 정하고 문서를 맞춘다

설계 6.4의 "켜는 조건", 7장.

**Files:**
- Modify(조건부): `src/main/resources/application.yml`
- Create: `docs/adr/0011-reserve-slots-for-pos.md`
- Modify: `docs/adr/README.md`, `docs/adr/0005-provider-isolation-and-safe-failover.md`, `docs/spec/decisions.md`, `docs/operations.md`(404행 부근의 지표 표, 591행의 "Circuit Breaker와 Bulkhead"), `README.md`(82행 테스트 수, 결과 표, 141행 한계), `docs/test-report.md`(9~12행의 테스트 수, 실행 시각과 커밋, 실행 명령, 측정 도구의 파이썬 테스트 수, 시나리오나 측정 절의 6a 추가, 118행 한계)

**Interfaces:**
- Consumes: Task 3의 다섯 판정과 결과 문서.

- [ ] **Step 1: 설정을 정한다.** 다섯 판정이 모두 참이고 쓴 회차가 모두 유효할 때만 `application.yml`의 `payment.gateway.resilience.pos-reserved-concurrent-calls`에 `4`를 적고, 주석에 뜻과 결과 문서를 적는다. 하나라도 거짓이면 적지 않는다.

- [ ] **Step 2: 켰으면 전체 테스트를 다시 돌린다.** 기본 설정이 모든 통합 테스트에 걸리기 때문이다. 기대값이 깨지면 고치지 말고 보고한다. 켜지 않았으면 Task 1의 합계를 쓴다.

- [ ] **Step 3: 문서를 고친다.** ADR 0011은 기존 ADR의 절 이름(상태, 상황, 결정, 검토한 대안, 결과, 근거)을 따른다. 켜지 않았으면 상태에 "구현, 기본 꺼짐"과 까닭을 적는다. 대안은 설계 4.1의 A·B·C, 치른 값은 온라인 상한이 결제사당 20건에서 16건으로 준 것(설정값), 실측한 온라인 `PAID` 건수의 차이(전후를 견주지 않았으면 "비교하지 않음"과 까닭), 설계 9장이다. "그 뒤로는 문서와 `demo/`만 바뀐다"처럼 이제 사실이 아닌 문장을 고친다. README의 "100 TPS를 넘는 처리량"은 잰 범위로 바꾸고, 재지 않은 것(취소의 1분 내 확정)은 남긴다.

- [ ] **Step 4: 문서의 수치를 대조한다.** 고친 문서에 나오는 6a의 수치를 결과 JSON과 스크립트로 맞춰 보고, 새로 건 링크가 가리키는 파일과 절이 있는지 확인한다.

- [ ] **Step 5: 커밋한다.**

```bash
git add src/main/resources/application.yml docs README.md && git commit -m "docs: 매장 몫 예약의 결정과 운영 안내"
```

- [ ] **Step 6: 마스터 설계서(PDF)의 바꿀 문안을 사용자에게 준다.** 저장소에 넣지 않는다. 대상은 1쪽(핵심 결과), 10쪽(부하), 11쪽(함께 쓰는 한도), 12쪽(채널 격리), 17쪽(검증 범위)이다. 판정이 거짓인 항목은 "구현·측정"이 아니라 실제 결과로 적는다.

---

### Task 5: 지연과 낮은 부하를 재는 인자

설계 6.6. **순서는 Task 3의 Step 3에서 멈춘 뒤, 아래 "바뀐 측정" 앞이다.** 앱 코드와 Mock은 바꾸지 않는다.

**Files:**
- Modify: `bench/payment/bench.py`, `channel.py`, `environment.py`, `load.js`, `test_bench.py`(추가), `README.md`

**Interfaces:**
- Produces: `bench.py channel … --online 50|100|150|200|300|400|500 … [--delay 100|300]`. `--delay`의 기본값은 100이다. 결과 JSON에 `delay_ms`(정수)를 담는다.

- [ ] **Step 1: 실패하는 테스트를 쓴다.**
  - `parse`: `--online 50`과 `150`을 받는다. `--delay`가 없으면 100이고 300을 받으며 200은 거부한다.
  - `Load`: `delay=300`이면 k6 환경 변수 `DELAY`가 `300`이고, 주지 않으면 `100`이다. 기존 명령이 만드는 `Load`도 `100`이다.
  - `run`: `--delay 300`이 `Load`까지 가고 결과의 `delay_ms`가 300이다.
- [ ] **Step 2: 실패를 확인한다.** Run: `cd bench/payment && python3 -m unittest`. Expected: 새 테스트만 실패한다.
- [ ] **Step 3: 구현한다.** `load.js`의 토큰은 `mock-delay-${DELAY}`이고 `DELAY`가 없으면 100이다. `Load`는 `POS_RATE`처럼 늘 명시해 넘긴다. 기존 명령이 보내는 요청은 그대로다(`mock-delay-100`).
- [ ] **Step 4: 통과를 확인하고 짧게 돌려 본다.** `python3 -m unittest`가 종료 코드 0. 이어서 `up`, `channel --jar bench/payment/work/6a.jar --label smoke-delay --online 50 --pos 5 --reserved 4 --delay 300 --warm 5 --seconds 20`, `down`. Expected: 종료 코드 0, 두 채널 모두 `201:PAID`, p50이 300ms 이상, `delay_ms`가 300.
- [ ] **Step 5: README의 인자와 결과 항목을 고치고 커밋한다.** `git commit -m "feat: channel 측정에 결제사 지연과 낮은 부하를 더한다"`

### 바뀐 측정 (Task 3의 Step 2~7을 대신한다)

무효인 회차와 멈출 때의 규칙, 문서의 형식은 Task 3 그대로다. 도구가 바뀌었으므로 측정 앞에 도구의 Codex 리뷰를 받고, jar의 커밋과 앱 코드가 같은지 다시 본다.

- **회차마다 커넥션 지표를 남긴다.** 도구는 회차마다 Prometheus를 새로 만들고 쓰는 커넥션 수를 결과에 담지 않는다. 그래서 측정을 돌리는 스크립트가 다음 회차를 시작하기 전에 본 구간의 값을 `work/results/<label>.pool.json`에 저장한다: 쓰는 커넥션과 대기의 평균·최대, 커넥션을 빌린 초당 횟수와 평균 사용 시간, 앱과 호스트의 CPU. 저장하지 못했으면 까닭을 적고, 그 회차의 풀의 영향은 "확인하지 못함"으로 둔다.
- [ ] **1단계(다시):** 온라인 50, 100, 150, 200을 차례로 한 번씩, `--pos 0 --reserved 0 --delay 300 --label s1d300-<온라인>`. 약 13분. 갈림길은 설계 6.6을 따른다.
- [ ] **2단계:** Task 3 Step 4의 순서표에서 100을 50으로 읽는다. 모두 `--pos 5 --delay 300`, 라벨은 `s2-<묶음>-<온라인>-<매장 몫>`. 12회, 약 39분.
- [ ] **회귀 확인 두 회:** 2단계 뒤에 `--online 200 --pos 5 --delay 100`을 `--reserved 0 --label s3-200-0`, `--reserved 4 --label s3-200-4`로 한 번씩.
- [ ] **판정과 문서:** Task 3 Step 5~7을 따른다. "회귀 없음"에는 위의 두 회를 넣는다(설계 6.6). 계산값은 지연을 나눠 적는다: 100ms는 초당 약 400건, 300ms는 매장 몫이 0이면 약 133건, 4면 온라인 약 107건. 결과 문서는 이미 있는 1단계 기록을 지우지 않고 뒤에 잇는다.

---

## 완료 뒤

- 코드가 테스트를 통과한 뒤 메인 스레드에서 Codex 리뷰를 받는다(최대 3회). 대상은 Task 1·2의 코드다. 측정 전에 받아야 고친 코드로 다시 재는 일을 피할 수 있으므로 **Task 2 뒤, Task 3 앞에** 한다. 리뷰로 앱이나 도구가 바뀌면 jar를 다시 만든다. 문서는 Task 4 뒤에 따로 받는다.
- 모두 끝나면 superpowers:finishing-a-development-branch로 합치는 방법을 정한다. push와 PR은 사용자가 시킬 때만 한다.
