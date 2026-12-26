# Phase 5b 지표·로컬 대시보드·알림 규칙 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** PDF p.17의 모니터링 항목과 앞 단계가 미룬 지표를 Prometheus 형식으로 내고, 저장소에 든 대시보드와 자동 테스트된 알림 규칙으로 보인다.

**Architecture:** 사건(시도 결과, 결제사 호출, 회로 전이, 선점 실패)은 코드에서 카운터·타이머로 세고, 상태(적체, 이슈, 스케줄, 포인트)는 `ops.metrics`가 전용 스레드에서 주기적 SQL로 게이지를 갱신한다. 시도 결과는 트랜잭션의 `afterCommit`에서만 세며, 기록 실패는 기록하는 쪽에서 삼킨다. Prometheus와 Grafana는 compose의 `monitoring` 프로파일로 띄운다.

**Tech Stack:** Java 21, Spring Boot 4.2.0(Actuator), Micrometer 1.18.0, `micrometer-registry-prometheus`, MySQL 9.7, Flyway, Testcontainers, JUnit 5, AssertJ, Prometheus v3.13.1(`promtool`), Grafana 13.1.1.

**Spec:** `docs/superpowers/specs/2026-12-26-phase5b-metrics-design.md`(이하 "설계", 커밋 `a0c4c2f`). 각 Task는 표시한 절을 함께 읽는다. 지표의 이름·태그·뜻은 설계 5장의 표가 기준이며 여기서 되풀이하지 않는다.

## Global Constraints

- 새 실행 의존성은 `io.micrometer:micrometer-registry-prometheus` 하나, 테스트 의존성은 `org.springframework.boot:spring-boot-micrometer-metrics-test` 하나다. 버전은 Boot BOM을 따른다(둘 다 Gradle 캐시에 있다). 주석·커밋·문서는 한국어, 이름은 영어.
- 태그에 결제 ID, 주문 참조, 회원·단말·운영자 ID, 외부 거래 ID, 토큰, `declineCode`, `rejectCode`, 예외 메시지를 넣지 않는다.
- 지표 기록의 예외가 결제·취소·복구·정산으로 나가지 않는다. 잡아서 예외 클래스 이름만 WARN으로 남긴다.
- 잠금 순서와 트랜잭션 경계를 바꾸지 않는다. 결제사 포트의 요청 타입에 채널을 더하지 않는다.
- `*.domain` 패키지는 Micrometer를 import하지 않는다. `settlement`는 `settlement`, `gateway.port`, `shared`만 import한다(`SettlementDependencyTest`).
- 시간 단위 지표는 `baseUnit("seconds")`를 준다. Prometheus 이름 끝에 `_seconds`가 붙는다. `mysql.row.lock.time`은 `milliseconds`다.
- JDBC에 넘기는 시각은 `LocalDateTime.ofInstant(x, ZoneOffset.UTC)`, 읽는 시각은 `getObject(.., LocalDateTime.class)`다(`ScheduleStateRepository`와 같은 방식).
- **기존 테스트 수정 원칙:** 허용하는 것은 (1) 이 계획이 바꾸는 생성자의 인자 추가, (2) 응답 헤더 타임아웃의 기대 사유를 `RESPONSE_TIMEOUT`으로 바꾸기, (3) `GatewayConfigTest`의 컨텍스트에 `SimpleMeterRegistry` 빈 추가뿐이다. 그 밖의 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 고정 sleep을 쓰지 않는다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로, Task 2~6과 8의 끝에서는 전체를 한 번 돌린다. 필터 실행과 전체 실행을 동시에 돌리지 않는다(결과 디렉터리가 같다). 전체 실행은 저장소 밖의 초기화 스크립트로 힙을 2GB로 올려 약 6분에 끝낸다.

  ```bash
  # <scratchpad>/heap.init.gradle.kts : allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
  caffeinate -i ./gradlew --offline --init-script <scratchpad>/heap.init.gradle.kts :test
  ```

  실행 뒤 `build/test-results/test/*.xml`의 `tests`·`failures`·`errors` 합을 적는다. 이미 알려진 간헐 실패(`OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`의 데드락)는 그 테스트만 다시 돌려 확인하고 보고에 적는다.
- 커밋 메시지는 한국어이고 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`을 붙인다.

## Review Focus

설계의 완료 조건이 직접 묻지 않지만 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 미리 만들어 둔 조합에 없는 결제사 이름: 예외 없이 새로 세고 반영은 정상으로 끝난다. 설정에서 빠진 결제사의 미확정 시도가 있으면 앱이 기동을 거부하므로(`ProviderReferenceGuard`) 평소에는 생기지 않는 상황이고, 기록기가 반영을 깨지 않는지만 본다. (Task 2)
2. 인스턴스 사이의 시계 차이로 시도의 생성 시각이 지금보다 뒤: 복구 소요 시간을 0으로 기록하고 반영은 그대로 끝난다. (Task 2)
3. DB가 잠깐 죽었다가 돌아옴: 집계 스레드가 죽지 않고 다음 주기에 값을 다시 갱신한다. (Task 4)
4. 결제사가 없는 이슈(은행 입금)와 있는 이슈가 섞임: 같은 지표 안에서 `NONE`과 결제사 이름으로 나뉘고 합계가 맞다. (Task 6)
5. 앱을 막 띄워 첫 집계가 끝나기 전에 수집됨: `MetricsSnapshotStale`이 곧바로 켜지지 않는다. (Task 7)

## File Structure

| 파일 | 책임 | Task |
|---|---|---|
| `payment/application/AttemptMeters.java` (새) | 시도 지표의 등록과 쓰기. Micrometer를 아는 유일한 결제 클래스 | 2 |
| `payment/application/AttemptMetrics.java` (새) | 커밋 뒤에만 쓰게 하고 예외를 삼키는 진입점 | 2 |
| `gateway/adapter/GatewayCallTimer.java` (새) | `payment.gateway.calls` 기록, 예외 삼킴 | 3 |
| `gateway/adapter/MeteredPaymentGateway.java`, `MeteredSettlementGateway.java` (새) | HTTP 어댑터를 감싸 결과를 `outcome`·`reason`으로 바꾼다 | 3 |
| `gateway/routing/ProviderCircuitMeters.java` (새) | 회로·Bulkhead 지표(`MeterBinder`) | 3 |
| `recovery/application/ClaimMetrics.java` (새) | 선점 실패 누계와 연속 실패 | 4 |
| `ops/metrics/SnapshotGroup.java`, `SnapshotJdbc.java`, `MetricsSnapshotRefresher.java`, `MetricsSnapshotScheduler.java`, `MetricsSnapshotProperties.java`, `MetricsSnapshotConfig.java` (새) | 주기 집계의 틀 | 4 |
| `ops/metrics/RecoverySnapshot.java`, `DbLockSnapshot.java` (새) | 15초 묶음 | 4 |
| `db/migration/V14__issue_opened_at.sql` (새) | `opened_at`과 인덱스 둘 | 5 |
| `settlement/application/ScheduleWindow.java` (새) | 행이 열려 있어야 할 영업일의 계산(`DailyChainWorker`에서 옮김) | 6 |
| `ops/metrics/SettlementSnapshot.java`, `PointSnapshot.java` (새) | 1분 묶음 | 6 |
| `monitoring/prometheus/prometheus.yml`, `rules/payment-lab.rules.yml`, `tests/payment-lab.test.yml` (새) | 수집, 규칙, 규칙 테스트 | 7 |
| `monitoring/grafana/provisioning/{datasources,dashboards}/*.yml`, `monitoring/grafana/dashboards/payment-lab.json` (새) | 데이터 소스와 대시보드 | 7 |
| `support/MeterProbe.java` (새, 테스트) | 지표 값 읽기와 증가분 비교 | 2 |

앞의 경로는 `src/main/java/com/paymentlab/`(SQL은 `src/main/resources/`), 테스트는 `src/test/java/com/paymentlab/`, `monitoring/`은 저장소 루트다.

---

### Task 1: 관리 포트와 Prometheus 노출

설계 5.1, 5.6의 히스토그램 설정.

**Files:**
- Modify: `build.gradle.kts`, `src/main/resources/application.yml`
- Test: `ops/metrics/MetricsEndpointTest.java`

**Interfaces:**
- Produces: 관리 포트의 `/actuator/prometheus`. 뒤의 Task는 지표를 `MeterRegistry` 빈에 등록만 하면 여기로 나온다.

- [ ] **Step 1: 의존성을 더한다.** `implementation("io.micrometer:micrometer-registry-prometheus")`, `testImplementation("org.springframework.boot:spring-boot-micrometer-metrics-test")`.

- [ ] **Step 2: 실패하는 테스트를 쓴다.** `@SpringBootTest(webEnvironment = RANDOM_PORT)`, `@AutoConfigureMetrics`(`org.springframework.boot.micrometer.metrics.test.autoconfigure`), `extends IntegrationTest`. `@LocalServerPort`, `@LocalManagementPort`로 두 포트를 받는다.

  | 테스트 | 단언 |
  |---|---|
  | `prometheusIsServedOnlyOnManagementPort` | 관리 포트의 `/actuator/prometheus`와 `/actuator/health`는 200, 결제 포트의 같은 두 경로는 404. 두 포트가 다르다 |
  | `otherEndpointsStayClosed` | 관리 포트의 `/actuator/env`, `/actuator/metrics`, `/actuator/heapdump`는 404 |
  | `httpHistogramHasTargetBoundary` | 결제 조회를 한 번 부른 뒤 수집 결과에 `http_server_requests_seconds_bucket`이 있고 그중 `le="0.5"`가 있다 |
  | `poolMetricsAreExposed` | 수집 결과에 `hikaricp_connections_pending`, `hikaricp_connections_acquire_seconds_bucket`이 있다 |

- [ ] **Step 3: 실패를 확인한다.** `./gradlew --offline :test --tests '*MetricsEndpointTest'` → 404 또는 포트 주입 실패로 FAIL.

- [ ] **Step 4: `application.yml`의 공통 `management`를 바꾼다.**

  ```yaml
  management:
    server:
      # 지표에는 인증이 없다. 같은 호스트에서만 닿는 것이 경계다
      port: 8081
      address: 127.0.0.1
    endpoints:
      web:
        exposure:
          include: health,info,prometheus
    metrics:
      distribution:
        percentiles-histogram:
          "[http.server.requests]": true
          "[payment.gateway.calls]": true
          "[payment.attempt.call]": true
          "[hikaricp.connections.acquire]": true
        slo:
          "[http.server.requests]": 500ms
        # minimum-expected-value와 maximum-expected-value도 위의 네 이름에 10ms, 10s로 둔다
  ```

  환경 변수 `MANAGEMENT_SERVER_PORT`, `MANAGEMENT_SERVER_ADDRESS`는 Boot의 기본 바인딩으로 동작한다. `RANDOM_PORT` 테스트에서는 Boot가 관리 포트를 임의 포트로 바꾸고, 그 밖의 테스트에는 웹 서버가 없어 관리 포트도 뜨지 않는다. 이것이 맞지 않아 포트가 충돌하면 `IntegrationTest`의 `@TestPropertySource`에 `management.server.port=0`을 더한다.

- [ ] **Step 5: 통과를 확인한다.** 같은 필터 → PASS. 이어서 `--tests '*AcceptanceTest'` → PASS(RANDOM_PORT 컨텍스트 여럿이 함께 뜬다).

- [ ] **Step 6: 커밋.** `관리 포트를 나누고 Prometheus 지표를 연다`

---

### Task 2: 시도 결과, 복구 소요, 채널별 호출 지연

설계 5.2, 5.3, 5.4의 "채널별 지연". 완료 조건 M-1~M-7.

**Files:**
- Create: `AttemptMeters.java`, `AttemptMetrics.java`, `support/MeterProbe.java`
- Modify: `gateway/routing/ProviderCircuits.java`, `payment/application/{PaymentCompletion,CancelCompletion,PaymentService,CancelService,Caller}.java`, `recovery/application/{RecoveryApplier,CancellationRecoveryApplier,CompensationApplier}.java`
- Test: `payment/application/AttemptMetersTest.java`(단위), `recovery/application/AttemptMetricsTest.java`(`extends CompensationScenarios`), `payment/application/CallerTest.java`(추가)

**Interfaces:**
- Consumes: `MeterRegistry` 빈.
- Produces:

  ```java
  // gateway.routing.ProviderCircuits에 추가. 설정된 결제사, 이름순
  public Set<String> providers()

  // payment.application, @Component. 쓰기만 하고 예외를 잡지 않는다
  public class AttemptMeters {
      public enum Operation { AUTHORIZE, CANCEL, COMPENSATION_CANCEL }
      public enum Phase { INITIAL, RECOVERY }
      public enum Result { APPROVED, DECLINED, UNKNOWN, NOT_SENT }
      @Autowired public AttemptMeters(MeterRegistry registry, ProviderCircuits circuits)
      AttemptMeters(MeterRegistry registry, Set<String> providers)   // 단위 테스트용
      /** reason이 null이면 태그는 NONE */
      public void countResult(String provider, Channel channel, Operation operation, Phase phase, Result result, NotSentReason reason)
      public void recordRecovery(String provider, Operation operation, Duration elapsed)
      public void recordCall(String provider, Channel channel, Operation operation, Duration elapsed)
  }

  // payment.application, @Component
  public class AttemptMetrics {
      public AttemptMetrics(AttemptMeters meters)
      /** 첫 응답을 반영했다. 활성 트랜잭션이 커밋된 뒤에 센다 */
      public void initial(Payment payment, PaymentAttempt attempt, Operation operation, Result result)
      public void initialNotSent(Payment payment, PaymentAttempt attempt, Operation operation, NotSentReason reason)
      /** 복구 조회로 확정했다. 결과와 소요 시간을 함께 커밋 뒤에 남긴다 */
      public void recovered(Payment payment, PaymentAttempt attempt, Operation operation, Result result, Instant now)
      /** 트랜잭션 밖의 결제사 호출. 바로 남긴다 */
      public void called(String provider, Channel channel, Operation operation, Duration elapsed)
  }

  // Caller에 추가: Member는 ONLINE, Terminal은 POS
  Channel channel();

  // support
  public final class MeterProbe {
      public static double count(MeterRegistry registry, String name, String... tags)      // 맞는 카운터의 합, 없으면 0
      public static long timerCount(MeterRegistry registry, String name, String... tags)   // 맞는 타이머의 건수 합, 없으면 0
      public static double totalSeconds(MeterRegistry registry, String name, String... tags)
      public static OptionalDouble gauge(MeterRegistry registry, String name, String... tags) // 없으면 빈 값
  }
  ```

  `NotSentReason`은 `payment.domain`의 것이다. `recovered`는 `NOT_SENT`면 사유를 `CONFIRMED_NOT_PROCESSED`로 둔다.

- [ ] **Step 1: 단위 테스트를 쓴다(`AttemptMetersTest`, `SimpleMeterRegistry`).**

  | 테스트 | 단언 |
  |---|---|
  | `registersEveryValidCombinationAtZero` | 결제사 A·B로 만들면 `payment.attempt.results` 카운터가 정확히 84개(결제사 2 × 채널 2 × (9+6+6))이고 모두 0. 설계 5.2의 조합 표와 같다 |
  | `countsUnlistedProvider` | 미리 만든 적 없는 결제사 `C`를 세면 1이 되고 예외가 없다 |
  | `negativeRecoveryIsRecordedAsZero` | `recordRecovery("A", AUTHORIZE, Duration.ofSeconds(-3))` → 건수 1, 합계 0 |
  | `recoveryBoundaries` | `payment.recovery.duration`의 경계가 10s, 30s, 1m, 5m, 10m, 30m, 1h |

- [ ] **Step 2: 통합 테스트를 쓴다(`AttemptMetricsTest`).** 레지스트리는 컨텍스트가 공유하므로 모두 실행 전후의 **증가분**으로 단언한다. `AttemptMeters`를 `@MockitoSpyBean`으로 둔다. 결제사 응답은 상위 클래스의 `gateway` 스파이로 만든다.

  | 테스트 | 단언(증가분) |
  |---|---|
  | `initialResultsAreCountedByProviderAndChannel` | 승인, 거절, `Unknown`을 한 건씩: `AUTHORIZE`·`INITIAL`의 `APPROVED`·`DECLINED`·`UNKNOWN` 각 1. 나머지 조합 0 |
  | `failoverCountsBothProviders` | A가 `NotSent(CONNECT_FAILED)`, B가 승인: A `NOT_SENT`·`CONNECT_FAILED` 1, B `APPROVED` 1 |
  | `lostResponseThenRecoveryIsCountedOnceEach` | `payWithLostResponse` 뒤 첫 조회는 `Pending`, 다음 조회는 승인: `INITIAL`·`UNKNOWN` 1, `RECOVERY`·`APPROVED` 1, `payment.recovery.duration` 1건이고 합계가 생성부터 확정까지의 테스트 시계 차이와 같다. `Pending` 뒤에는 증가가 없다 |
  | `recoveryNotSentHasConfirmedReason` | 기한이 지난 `NotFoundFinal`: `RECOVERY`·`NOT_SENT`·`CONFIRMED_NOT_PROCESSED` 1 |
  | `cancelAndCompensationAreSeparated` | 고객 취소의 확정·거절·미확정 후 확정은 `CANCEL`, 보상 취소의 확정·거절·미확정 후 확정은 `COMPENSATION_CANCEL`로만 늘어난다 |
  | `compensationStartCountsAuthorizationAsApproved` | `startCompensation` 직후 `AUTHORIZE`·`INITIAL`·`APPROVED` 1, `COMPENSATION_CANCEL`은 0 |
  | `amountMismatchIsUnknown` | 금액이 다른 취소 응답: `CANCEL`·`INITIAL`·`UNKNOWN` 1 |
  | `rolledBackResultIsNotCounted` | `TransactionTemplate` 안에서 `PaymentCompletion.applyResult(승인)`가 **정상으로 돌아온 뒤** `setRollbackOnly()` → 결과 증가 0. 같은 방식으로 `CancelCompletion.applyResult`와 `RecoveryApplier.apply`도 0(소요 시간 포함). 이어진 복구가 실제로 확정하면 `RECOVERY`만 1. 반영 도중 예외를 던지게 하면 기록 코드에 닿기 전에 끝나 `afterCommit`이 없어도 통과하므로 그 방법은 쓰지 않는다 |
  | `discardedResponseAndReplayAreNotCounted` | 복구가 먼저 확정한 시도에 늦은 `applyResult`, 같은 멱등 키 재요청: 증가 0 |
  | `failingMetersDoNotChangePaymentCancelOrRecovery` | `AttemptMeters`의 세 쓰기 메서드가 모두 예외를 던지게 하고 결제·취소·복구 확정: 응답과 DB 상태가 정상일 때와 같고, 복구 작업은 `DONE`, `apply_failure_count` 0, `last_failure` null |
  | `posAndOnlineChannels` | 같은 시나리오를 단말로 실행하면 `POS`만 늘고, `payment.attempt.call`도 `AUTHORIZE`·`CANCEL` 각각 `POS`다 |
  | `callTimerSkipsRequestsNotSentByCircuit` | 게이트웨이가 `NotSent(CIRCUIT_OPEN)`, `NotSent(BULKHEAD_FULL)`이거나 예외를 던지면 `payment.attempt.call` 증가 0. `CONNECT_FAILED`면 1 |
  | `unregisteredProviderNameDoesNotBreakApply` | 시도의 `provider`를 SQL로 `C`로 바꾸고 조회를 승인으로 스텁한 뒤 복구: 결제 `PAID`, `C`의 `RECOVERY`·`APPROVED` 1 |

- [ ] **Step 3: 실패를 확인한다.** `./gradlew --offline :test --tests '*AttemptMet*Test' --tests '*CallerTest'` → 컴파일 실패.

- [ ] **Step 4: `AttemptMeters`를 구현한다.** 생성자에서 설계 5.2의 유효 조합을 0으로 등록한다. 음수 시간은 0으로 올린다. `payment.recovery.duration`은 `serviceLevelObjectives`만 쓰고 백분위 히스토그램은 켜지 않는다. 쓰기 메서드가 public인 것은 다른 패키지의 통합 테스트가 스파이로 막기 때문이다. 운영 코드는 `AttemptMetrics`만 부른다.

- [ ] **Step 5: `AttemptMetrics`를 구현한다.** 결제사·채널·시각 등 값은 **호출 시점에** 꺼내 두고 `afterCommit`에서는 `AttemptMeters`만 부른다. 엔티티를 콜백에서 읽지 않는다. 등록과 쓰기 모두 `RuntimeException`을 잡아 `log.warn("시도 지표 기록 실패: exception={}", 클래스 이름)`만 남긴다. `recovered`의 결과와 소요 시간은 따로 잡아 하나가 실패해도 다른 하나는 남긴다.

- [ ] **Step 6: 반영하는 다섯 클래스에서 부른다.** 결과를 반영하는 `applier` 호출과 같은 분기에 둔다.

  | 클래스 | 분기 → 호출 |
  |---|---|
  | `PaymentCompletion.applyResult` | `Approved`·`Declined`·`Unknown` → `initial(AUTHORIZE, ..)`, `NotSent` → `initialNotSent` |
  | `PaymentCompletion.failover` | `closeForFailover` 뒤 이전 시도로 `initialNotSent` |
  | `CancelCompletion` | 확정 → `APPROVED`, 거절 → `DECLINED`, 미확정과 금액 불일치 → `UNKNOWN` (`CANCEL`, `initial`) |
  | `CompensationApplier` | 위와 같되 `COMPENSATION_CANCEL` |
  | `RecoveryApplier` | 승인·거절·확정 미처리만 `recovered(AUTHORIZE, ..)`. `reschedule` 경로는 부르지 않는다 |
  | `CancellationRecoveryApplier` | 확정·거절·확정 미처리만 `recovered`. `compensating`이면 `COMPENSATION_CANCEL`, 아니면 `CANCEL` |

- [ ] **Step 7: `PaymentService`와 `CancelService`의 포트 호출을 잰다.** `gateway.authorize`는 우회의 호출마다, `gateway.cancel`은 한 번. 결과가 `NotSent(CIRCUIT_OPEN | BULKHEAD_FULL)`이면 남기지 않는다. 예외로 끝난 호출은 남기지 않고 예외를 그대로 던진다(Bulkhead를 기다리다 인터럽트되면 부르지 않고 예외가 나므로, 여기서는 실제로 불렀는지 알 수 없다. 실제로 부른 뒤의 예외는 `payment.gateway.calls`의 `EXCEPTION`에 남는다). 채널은 `command.caller().channel()`이다. `PaymentService`의 호출은 `callWithFailover(PreparedPayment)` 안에 있어 `command`가 없으므로, `pay`에서 구한 채널을 이 메서드의 인자로 더해 넘긴다.

- [ ] **Step 8: 통과를 확인한다.** Step 3의 필터 → PASS. 전체 실행 → 실패 0.

- [ ] **Step 9: 커밋.** `결제·취소·보상 시도의 결과와 복구 소요, 채널별 호출 지연을 지표로 센다`

---

### Task 3: 결제사 호출 타이머, 응답 타임아웃 구분, 회로 지표

설계 5.4, 5.5. 완료 조건 M-8, M-9.

**Files:**
- Create: `GatewayCallTimer.java`, `MeteredPaymentGateway.java`, `MeteredSettlementGateway.java`, `ProviderCircuitMeters.java`
- Modify: `gateway/adapter/{HttpPaymentGateway,HttpSettlementGateway,GatewayConfig}.java`
- Test: `gateway/adapter/MeteredGatewayTest.java`, `gateway/routing/ProviderCircuitMetersTest.java`, `payment/GatewayMetricsWiringTest.java`, 기존 `HttpPaymentGatewayTest`, `HttpSettlementGatewayTest`, `GatewayConfigTest`

**Interfaces:**
- Consumes: `MeterProbe`, `ProviderCircuits.providers()`(Task 2).
- Produces:

  ```java
  // gateway.adapter
  final class GatewayCallTimer {
      GatewayCallTimer(MeterRegistry registry)
      /** call을 실행하고 시간과 결과를 남긴다. 예외면 outcome=EXCEPTION, reason=NONE으로 남기고 다시 던진다 */
      <R> R time(String provider, String operation, Supplier<R> call, Function<R, Outcome> classify)
      record Outcome(String outcome, String reason) {}   // reason이 없으면 "NONE"
  }
  public class MeteredPaymentGateway implements PaymentGateway { MeteredPaymentGateway(PaymentGateway delegate, GatewayCallTimer timer) }
  public class MeteredSettlementGateway implements SettlementGateway { MeteredSettlementGateway(SettlementGateway delegate, GatewayCallTimer timer) }

  // HttpPaymentGateway
  static final String REASON_RESPONSE_TIMEOUT = "RESPONSE_TIMEOUT";
  /** 원인 체인에 HttpConnectTimeoutException이 아닌 HttpTimeoutException이 있으면 RESPONSE_TIMEOUT, 아니면 COMMUNICATION_ERROR */
  static String communicationReason(Throwable failure)

  // gateway.routing
  @Component public class ProviderCircuitMeters implements MeterBinder { ProviderCircuitMeters(ProviderCircuits circuits) }
  ```

- [ ] **Step 1: 타임아웃 테스트를 고치고 더한다.** `HttpPaymentGatewayTest`의 `plainHttpTimeoutIsUnknown`, `httpTimeoutWithConnectCauseIsUnknown`, `readTimeoutIsUnknown`, `cancelTimeoutIsUnknown`과 `HttpSettlementGatewayTest`에서 연결은 받고 응답하지 않는 서버의 두 단언(157행, 174행)은 기대 사유를 `RESPONSE_TIMEOUT`으로 바꾼다. `bodyStallAfterHeadersIsTimedOut`과 연결 거부·연결 끊김 테스트는 **그대로 둔다**. 더하는 것:

  | 테스트 | 단언 |
  |---|---|
  | `readTimeoutReasonOnEveryOperation` | 응답하지 않는 서버에 `inquire`·`cancel`·`inquireCancellation` → 각각 `Failed`·`CancelResult.Unknown`·`Failed`, 사유는 모두 `RESPONSE_TIMEOUT` |
  | `connectTimeoutKeepsExistingReason` | `HttpConnectTimeoutException`을 던지는 클라이언트: `authorize` → `NotSent(CONNECT_FAILED)`, `cancel` → `Unknown("COMMUNICATION_ERROR")` |
  | `readTimeoutStaysNoResponse`(정산) | `submit` → `Unknown("RESPONSE_TIMEOUT", true)`, `download` → `Unavailable("RESPONSE_TIMEOUT")` |

- [ ] **Step 2: 계측 테스트를 쓴다(`MeteredGatewayTest`, 가짜 위임 대상 + `SimpleMeterRegistry`).**

  | 테스트 | 단언 |
  |---|---|
  | `recordsOutcomeAndReasonPerOperation` | 포트 결과 타입 전부에 대해 설계 5.4의 `operation`과, 타입 이름을 대문자 스네이크로 바꾼 `outcome`(`NOT_FOUND_FINAL`, `TOO_LARGE` 등)이 한 건씩. `Unknown`·`Failed`·`Unavailable`·`NotSent`는 `reason`이 그 사유, 나머지는 `NONE` |
  | `neverExposesProviderCodes` | `Declined("SECRET-1")`, `Rejected("SECRET-2", ..)` 뒤 레지스트리의 어떤 태그 값에도 `SECRET`이 없다 |
  | `exceptionIsRecordedAndRethrown` | 위임 대상이 던진 예외가 같은 객체로 나오고 `EXCEPTION` 1건 |
  | `failingRegistryDoesNotChangeResult` | 타이머 등록이 예외를 던지는 레지스트리에서도 결과가 그대로 돌아온다 |
  | `openCircuitDoesNotReachTimer` | `ResilientPaymentGateway(MeteredPaymentGateway(가짜))`에서 회로를 `transitionToOpenState()`로 연 뒤 `authorize` → `NotSent(CIRCUIT_OPEN)`, `payment.gateway.calls` 0건 |

- [ ] **Step 3: 회로 지표 테스트를 쓴다(`ProviderCircuitMetersTest`).**

  | 테스트 | 단언 |
  |---|---|
  | `stateGaugeHasSingleOne` | 처음에는 결제사마다 `CLOSED`만 1. 실패를 최소 호출 수만큼 기록해 열면 `OPEN`만 1이고 나머지 상태는 0 |
  | `transitionsStartAtZero` | 바인딩 직후 결제사 × 모든 상태의 `payment.gateway.circuit.transitions`가 0으로 있다. 한 번 열면 `to=OPEN` 1, 열린 회로에 요청을 더 보내도 1 |
  | `bulkheadGaugeFollowsPermits` | 자리 하나를 얻으면 1 줄고 돌려주면 돌아온다 |

  실제 빈의 연결은 `payment/GatewayMetricsWiringTest.java`(`extends IntegrationTest`, 게이트웨이를 스텁하지 않는다)로 확인한다. A의 시도 결과·`payment.gateway.calls`·회로 전이의 증가분을 함께 단언한다.

  | 테스트 | 단언 |
  |---|---|
  | `permitDeniedAfterAttemptIsNotSentWithoutCall` | A의 회로를 HALF_OPEN으로 옮기고 허용 수(3)를 `tryAcquirePermission`으로 다 쓴 뒤 결제(라우터는 HALF_OPEN을 후보로 둔다) → A의 `NOT_SENT`·`CIRCUIT_OPEN` 1, A의 호출 0, B가 승인. 전이 증가 0 |
  | `openProviderExcludedByRouterLeavesNoTrace` | A의 회로를 연 다음 기준값을 잡고 결제 → A의 세 지표 증가 모두 0, B의 `APPROVED` 1·호출 1 |
  | `realCallIsTimedOnce` | 정상 결제 → A의 `AUTHORIZE`·`APPROVED` 호출 1건, 시도 결과 1건 |

- [ ] **Step 4: 실패를 확인한다.** `./gradlew --offline :test --tests 'com.paymentlab.gateway.*' --tests '*GatewayMetricsWiringTest'` → FAIL.

- [ ] **Step 5: 구현한다.** `GatewayConfig`는 `new ResilientPaymentGateway(new MeteredPaymentGateway(new HttpPaymentGateway(..), timer), circuits)`와 `new MeteredSettlementGateway(new HttpSettlementGateway(..), timer)`로 조립하고 `MeterRegistry`를 인자로 받는다. 결과 분류는 sealed 타입의 `switch`로 써서 새 결과 타입이 생기면 컴파일이 깨지게 한다. 원인 체인 탐색은 기존 `MAX_CAUSE_DEPTH`를 따른다. 어댑터의 로그에 찍는 사유도 같은 값을 쓴다.

- [ ] **Step 6: 통과를 확인한다.** Step 4의 필터 → PASS. 전체 실행 → 실패 0.

- [ ] **Step 7: 커밋.** `결제사 호출 시간과 회로 상태를 지표로 내고 응답 타임아웃을 구분한다`

---

### Task 4: 선점 실패 지표와 주기 집계의 틀, 복구·DB 락 묶음

설계 5.6의 락 대기, 5.7의 복구·실행 방식. 완료 조건 M-10, M-13c, M-14.

**Files:**
- Create: `ClaimMetrics.java`, `ops/metrics/`의 여섯 틀 파일과 `RecoverySnapshot.java`, `DbLockSnapshot.java`
- Modify: `recovery/application/RecoveryWorker.java`, `application.yml`, `support/IntegrationTest.java`, `RecoveryWorkerRegistrationTest`·`RecoveryParkingTest`(생성자 인자)
- Test: `recovery/application/ClaimMetricsTest.java`, `ops/metrics/MetricsSnapshotRefresherTest.java`, `MetricsSnapshotSchedulerTest.java`, `RecoverySnapshotTest.java`, `DbLockSnapshotTest.java`

**Interfaces:**
- Produces:

  ```java
  // recovery.application, @Component. 두 메서드 모두 예외를 던지지 않는다
  public class ClaimMetrics { ClaimMetrics(MeterRegistry registry); void failed(); void succeeded(); }
  // RecoveryWorker 생성자의 마지막 인자로 더한다
  RecoveryWorker(RecoveryClaimer, List<RecoveryHandler<?>>, RecoveryProperties, RecoveryFailureRecorder, ClaimMetrics)

  // ops.metrics
  public interface SnapshotGroup {
      enum Cadence { FAST, SLOW }
      String name();                 // recovery, db_lock, settlement, point
      Cadence cadence();
      void refresh(Instant now);     // 실패하면 예외. 모든 쿼리가 끝난 뒤에 게이지를 바꾼다
  }
  @Component public class SnapshotJdbc { public SnapshotJdbc(DataSource); JdbcTemplate template(); static LocalDateTime utc(Instant); }  // 쿼리 제한 5초
  @Component class MetricsSnapshotRefresher { MetricsSnapshotRefresher(List<SnapshotGroup>, MeterRegistry, Clock); void refresh(Cadence cadence); }
  class MetricsSnapshotScheduler implements SmartLifecycle { MetricsSnapshotScheduler(MetricsSnapshotRefresher, MetricsSnapshotProperties); }
  @ConfigurationProperties("payment.metrics.snapshot")
  record MetricsSnapshotProperties(@DefaultValue("true") boolean enabled, @DefaultValue("15s") Duration interval, @DefaultValue("1m") Duration settlementInterval)
  // 각 묶음은 (SnapshotJdbc, MeterRegistry, 필요한 설정)을 받는 public @Component이고 생성자도 public이다(다른 패키지의 테스트가 직접 만든다)
  RecoverySnapshot(SnapshotJdbc, MeterRegistry, RecoveryProperties)
  DbLockSnapshot(SnapshotJdbc, MeterRegistry)
  ```

- [ ] **Step 1: 선점 지표 테스트를 쓴다(`extends RecoveryScenarios`, `claimer` 스파이).**

  | 테스트 | 단언 |
  |---|---|
  | `consecutiveFailuresGrowAndReset` | 선점이 두 번 연속 예외 → 누계 +2, 연속 2. 작업이 없어 빈 결과 → 연속 0, 누계 그대로 |
  | `successBetweenFailuresResets` | 실패, 성공, 실패 → 누계 +2, 연속 1 |
  | `workerBehaviorIsUnchanged` | 선점 예외 때 `runOnce`가 던지지 않고 그때까지의 선점 수를 돌려준다 |

- [ ] **Step 2: 틀의 단위 테스트를 쓴다(가짜 묶음 + `SimpleMeterRegistry` + `MutableClock`).**

  | 테스트 | 단언 |
  |---|---|
  | `failingGroupDoesNotStopOthers` | 세 묶음 중 가운데가 예외 → 앞뒤는 실행되고 `payment.metrics.snapshot.last.success`는 앞뒤만 지금 시각, 실패한 묶음은 앞선 성공 시각 그대로 |
  | `lastSuccessStartsAtZero` | 한 번도 돌지 않으면 묶음마다 0 |
  | `refreshRunsOnlyRequestedCadence` | `FAST`는 `FAST` 묶음만 부른다 |
  | `schedulerSurvivesErrorAndRunsAgain` | 첫 실행이 `Error`를 던져도 다음 주기가 돈다(래치로 기다린다). 간격은 테스트에서 10ms |
  | `firstRunIsImmediate` | 간격이 1시간이어도 시작 직후 두 간격의 묶음이 한 번씩 돈다 |
  | `stopPreventsFurtherRuns` / `rejectsNonPositiveIntervals` | 멈춘 뒤 실행 0 / 0 이하의 간격이면 생성 실패 |

- [ ] **Step 3: 복구 묶음 테스트를 쓴다.** `extends RecoveryScenarios`. 묶음은 테스트가 새 `SimpleMeterRegistry`로 직접 만든다. 작업 행은 `prepareSending`으로 만들고 상태·시각은 SQL로 바꾼다.

  | 테스트 | 단언 |
  |---|---|
  | `emptyDatabaseReportsZeros` | 작업 유형 3 × 상태 2의 `payment.recovery.tasks`와 유형별 네 게이지가 모두 0으로 있다 |
  | `freshPaymentIsPendingButNotOverdue` | `PENDING` 1, `overdue` 0 |
  | `overdueExcludesLeasedTasks` | 90초 지난 작업 둘 중 하나는 유효한 lease → `overdue` 1, `overdue.age.max` 90. lease가 만료되면 2 |
  | `unresolvedLongUsesAlertAfter` | 생성 29분 59초 → `long` 0, 30분 → 1. `unresolved.age.max`는 1800 |
  | `parkedUnresolvedCountsButRejectedDoesNot` | `PARKED`이고 시도가 `UNKNOWN`이면 나이에 들어가고, 시도가 `REJECTED`면 `tasks{PARKED}`에만 든다 |

- [ ] **Step 4: DB 락 묶음과 실패 복귀 테스트를 쓴다.**

  | 테스트 | 단언 |
  |---|---|
  | `rowLockWaitIsCounted` | 집계해 `waits`의 기준값을 잡는다. 한 연결이 `orders` 행을 잠근 채 두 번째 연결이 같은 행을 기다리게 하고, `Innodb_row_lock_current_waits`가 1 이상이 될 때까지 상태를 읽어 기다린 뒤 집계 → `waits`가 기준값보다 크고 `current.waits` ≥ 1. 잠금을 풀고 두 번째 연결이 끝난 뒤 집계 → `current.waits` 0, `time`이 기준값보다 크다. `waits`는 기다리기 **시작할 때** 오르므로 해제 뒤의 증가를 기대하지 않는다(MySQL 9.7에서 확인) |
  | `failureKeepsLastValueThenRecovers` | 정상 집계 → `DataSource`를 예외를 던지게 바꿔 집계 → 값은 그대로, 마지막 성공 시각도 그대로 → 되돌리고 집계 → 둘 다 갱신 |

- [ ] **Step 5: 실패를 확인한다.** `./gradlew --offline :test --tests 'com.paymentlab.ops.metrics.*' --tests '*ClaimMetricsTest'` → 컴파일 실패.

- [ ] **Step 6: 구현한다.**
  - `RecoveryWorker`: 선점이 예외 없이 돌아오면(빈 결과 포함) `succeeded()`, `catch`에서 `failed()`.
  - `RecoverySnapshot`의 조건: `overdue`는 `state='PENDING' AND next_run_at <= :now AND (lease_until IS NULL OR lease_until < :now)`(`claimNextDue`와 같다). `unresolved`는 `state IN ('PENDING','PARKED')`이고 시도가 `SENDING`·`UNKNOWN`인 것의 `payment_attempt.created_at`. 유형은 `RecoveryTask`의 상수 셋을 0으로 채우고, DB에 다른 유형이 있으면 그 이름으로 함께 낸다.
  - `DbLockSnapshot`: `SHOW GLOBAL STATUS WHERE Variable_name IN (...)`. `waits`와 `time`은 `FunctionCounter`, `current.waits`는 게이지다. MySQL이 재시작해 값이 줄어도 그대로 낸다.
  - 게이지는 `MultiGauge`로 두고 `register(rows, true)`로 갱신한다(없어진 조합이 지워진다). `MultiGauge`는 필드로 잡아 둔다.
  - `MetricsSnapshotScheduler`: `SettlementScheduler`와 같은 모양. 데몬 스레드 `metrics-snapshot` 하나, `FAST`는 `interval`, `SLOW`는 `settlementInterval`, 첫 지연 0, `Throwable`을 잡는다.
  - `MetricsSnapshotConfig`: `payment.metrics.snapshot.enabled`가 true(기본)일 때만 스케줄러 빈을 만든다. 나머지 빈은 항상 있다.
  - `application.yml`에 세 설정과 설명 주석. `IntegrationTest`에 `payment.metrics.snapshot.enabled=false`.

- [ ] **Step 7: 통과를 확인한다.** Step 5의 필터와 `--tests 'com.paymentlab.recovery.*'` → PASS. 전체 실행 → 실패 0.

- [ ] **Step 8: 커밋.** `복구 적체와 선점 실패, DB 락 대기를 지표로 낸다`

---

### Task 5: V14 — 이슈가 `OPEN`이 된 시각

설계 5.8. 완료 조건 M-11의 상태 부분, M-12.

**Files:**
- Create: `V14__issue_opened_at.sql`
- Modify: `settlement/domain/ReconciliationIssue.java`
- Test: `settlement/domain/ReconciliationIssueTest.java`(추가), `settlement/infrastructure/V14MigrationTest.java`

**Interfaces:**
- Produces: 컬럼 `reconciliation_issue.opened_at`, `public Instant openedAt()`.

- [ ] **Step 1: 도메인 테스트를 쓴다.** 설계 5.8의 표 한 줄에 하나씩.

  | 테스트 | 단언 |
  |---|---|
  | `openedAtIsSetOnlyWhenRaisedOpen` | `OPEN`으로 생기면 T0, `WAITING`이면 null |
  | `waitingToOpenSetsOpenedAt` | T0 `WAITING` → T1 `OPEN` → `openedAt` T1, `firstSeenAt` T0 |
  | `stayingOpenKeepsOpenedAt` | T0 `OPEN` → T1 `OPEN`(금액 다름) → T0 |
  | `resolvedAndClosedKeepOpenedAtAndReopenResets` | T0 `OPEN` → T1 해소 → T0. T2 다시 `OPEN` → T2. `CLOSED`에서 금액이 달라져 열려도 같다 |
  | `backToWaitingClears` | `OPEN`·`RESOLVED` → `WAITING` → null |
  | `closedWithSameAmountsKeepsOpenedAt` | 수동 종결 뒤 같은 금액으로 다시 봄 → 그대로 |
  | `waitingResolvedDirectlyHasNoOpenedAt` | `WAITING` → 해소 → null |

- [ ] **Step 2: 이관 테스트를 쓴다(`V13MigrationTest`의 `withMigratedDb` 방식, 13 → 14).**

  | 테스트 | 단언 |
  |---|---|
  | `existingRowsHaveNoOpenedAt` | 네 상태의 이슈를 넣고 적용 → 네 행 모두 `opened_at` null, 다른 컬럼 그대로 |
  | `indexesExist` | `idx_reconciliation_issue_opened_resolved(opened_at, resolved_at)`, `idx_point_reservation_status_created(status, created_at)` |

  같은 클래스에 `legacyOpenIssueStaysEmptyWhenSeenAgain`: `opened_at`이 비어 있는 `OPEN` 행을 SQL로 넣고 리포지터리로 읽어 `observe(OPEN)` 뒤 저장 → 여전히 null.

- [ ] **Step 3: 실패를 확인한다.** `./gradlew --offline :test --tests '*ReconciliationIssueTest' --tests '*V14MigrationTest'` → FAIL.

- [ ] **Step 4: 구현한다.** `observe`에서 상태를 바꾸기 **전의** 상태로 판단한다: 새 상태가 `OPEN`이 아니면 null, 앞 상태가 `OPEN`이 아니면 지금, 앞 상태도 `OPEN`이면 그대로. 시각은 기존 `truncate`를 거친다. SQL 파일 머리에 "적용 전에 옛 버전 앱을 모두 내린다"와 이유를 적는다.

- [ ] **Step 5: 통과를 확인한다.** Step 3의 필터와 `--tests 'com.paymentlab.settlement.*'` → PASS. 전체 실행 → 실패 0.

- [ ] **Step 6: 커밋.** `대사 이슈가 OPEN이 된 시각을 남긴다(V14)`

---

### Task 6: 정산·포인트 묶음

설계 5.7의 정산·포인트. 완료 조건 M-11, M-13, M-13a, M-13b.

**Files:**
- Create: `ScheduleWindow.java`, `SettlementSnapshot.java`, `PointSnapshot.java`
- Modify: `settlement/batch/DailyChainWorker.java`
- Test: `settlement/application/ScheduleWindowTest.java`, `ops/metrics/SettlementSnapshotTest.java`, `PointSnapshotTest.java`, `settlement/batch/DailyChainWorkerTest.java`(M-13a 한 건 추가), `settlement/batch/ReconcileJobTest.java`(M-13b 한 건 추가)

**Interfaces:**
- Consumes: `SnapshotGroup`, `SnapshotJdbc`(Task 4), `opened_at`(Task 5).
- Produces:

  ```java
  // settlement.application
  public final class ScheduleWindow {
      /** 따라잡기 범위의 첫 영업일: max(오늘 - lookbackDays, startDate) */
      public static LocalDate firstDay(Instant now, BusinessCalendar calendar, SettlementProperties.Schedule schedule)
      /** 지금 행이 열려 있어야 하는 영업일(오름차순). startDate가 없으면 빈 목록. enabled는 보지 않는다 */
      public static List<LocalDate> dueDays(Instant now, BusinessCalendar calendar, SettlementProperties.Schedule schedule)
  }
  // ops.metrics
  @Autowired public SettlementSnapshot(SnapshotJdbc, MeterRegistry, BusinessCalendar, SettlementProperties)
  public SettlementSnapshot(SnapshotJdbc, MeterRegistry, BusinessCalendar, SettlementProperties.Schedule)  // 테스트가 켜진 스케줄로 만든다
  PointSnapshot(SnapshotJdbc, MeterRegistry)
  ```

- [ ] **Step 1: `ScheduleWindowTest`를 쓴다.** 시간대 `Asia/Seoul`, `start-delay` 10분, `lookback-days` 7.

  | 테스트 | 단언 |
  |---|---|
  | `dayIsDueOnlyAfterStartDelay` | 그 영업일의 끝 + 10분 − 1µs → 없음, + 10분 → 있음 |
  | `startsAtStartDateOrLookback` | 시작일이 최근이면 시작일부터, 오래됐으면 오늘 − 7일부터 |
  | `withoutStartDateNothingIsDue` | 빈 목록 |

- [ ] **Step 2: `ScheduleWindow`를 만들고 `DailyChainWorker.openAndExpireDays`가 쓰게 한다.** 동작은 바꾸지 않는다. 만료 기준일은 지금처럼 `firstDay`다(시작일이 없으면 오늘 − `lookbackDays`). `./gradlew --offline :test --tests '*ScheduleWindowTest' --tests '*DailyChainWorkerTest'` → 새 테스트와 기존 테스트 모두 PASS.

- [ ] **Step 3: 정산 묶음 테스트를 쓴다(`extends IntegrationTest`, 새 `SimpleMeterRegistry`, 행은 SQL로 넣는다).**

  | 테스트 | 단언 |
  |---|---|
  | `issuesAreGroupedWithProviderOrNone` | `DEPOSIT_SHORT` `OPEN` A 2건, 결제사 없는 `UNMATCHED_DEPOSIT` `OPEN` 1건, `NOT_DEPOSITED` `WAITING` B 1건, `RESOLVED` 1건 → 2, 1(`NONE`), 1. 모든 행의 합이 4. `handling` 태그가 `IssueType`과 같다 |
  | `differenceSumsAbsoluteOpenAmounts` | `OPEN`의 차이 −300, +200, null → 500. `WAITING`의 차이는 빠진다 |
  | `longMinDifferenceDoesNotFail` | 차이 `-9223372036854775808` → 9.223372036854775808E18, 예외 없음 |
  | `resolutionAverageSkipsNeverOpened` | `opened_at`이 있는 `RESOLVED` 60초·120초, `CLOSED` 30초, `opened_at` 없는 `RESOLVED` 1건, 31일 전에 끝난 1건 → `RESOLVED` 평균 90·건수 2, `CLOSED` 30·1 |
  | `disappearedIssueTypeIsRemoved` | 이슈를 지우고 다시 집계 → 그 조합의 게이지가 없다 |
  | `scheduleDaysAndExpiredWindow` | `EXPIRED` 둘(2일 전, 4일 전에 끝남), `OPEN` 하나 → `days{EXPIRED}` 2, `expired.recent` 1, `open.age.max`는 그 영업일의 끝부터 지난 초 |
  | `missingDaysOnlyWhenEnabled` | 켜진 스케줄에서 있어야 할 3일 중 1일만 행이 있음 → 2. 같은 상태에서 꺼진 스케줄 → 0 |
  | `reconcileLatestUsesRunIdNotTime` | 시작 시각이 같은 `SUCCEEDED`(ID 작음)와 `FAILED`(ID 큼) → `FAILED`만 1, `last.success`는 앞 실행의 시작 시각. `RUNNING`이 더 큰 ID면 `RUNNING`만 1 |
  | `noReconcileYet` | `latest`는 네 상태 모두 0, `last.success`는 없음 |

- [ ] **Step 4: 포인트 묶음과 M-13a, M-13b 테스트를 쓴다.**

  | 테스트 | 단언 |
  |---|---|
  | `balancesAndHeldReservations`(`PointSnapshotTest`) | 두 회원의 잔액·예약 합, `HELD` 2건과 가장 오래된 것의 나이. `CONFIRMED`는 빠진다. 비면 모두 0 |
  | `stuckResumeIsVisibleWithoutAnyDayRow`(`DailyChainWorkerTest`) | 기존 `interruptedClose` + `failEveryCloseChunk`로 이어 가기를 실패시키고 영업일 행을 지우고 `testTime.advance(1분)` 뒤 주기 실행 → 행 0건. 켜진 스케줄의 묶음을 집계 → `missing.days` > 0, `prepared.age` 60 |
  | `partiallyCommittedReconcileShowsFailed`(`ReconcileJobTest`) | 대사를 성공시키고 집계한다. 두 판정 단위의 결과가 달라지도록 데이터를 바꾼다(예: 매입 기한을 넘겨 카드 원장 둘의 `NOT_ACQUIRED`가 `WAITING` → `OPEN`이 되게 한다). `IssueRecorder`를 `@MockitoSpyBean`으로 두고 `apply`의 `stage`가 `ACQUISITION`인 두 번째 호출에서만 예외를 던지게 해 다시 대사(승인 단계가 매입 단계보다 먼저 같은 메서드를 부르므로 `beforeIssueWrite`의 호출 수로는 매입 판정에 닿지 못한다) → DB에서 한 건만 `OPEN`으로 바뀐 것을 먼저 확인하고, 집계한 `settlement.issues`의 `NOT_ACQUIRED`가 `OPEN` 1·`WAITING` 1, `latest{FAILED}` 1 |

- [ ] **Step 5: 실패를 확인한다.** `./gradlew --offline :test --tests 'com.paymentlab.ops.metrics.*'` → 컴파일 실패.

- [ ] **Step 6: 두 묶음을 구현한다.** `cadence`는 둘 다 `SLOW`. 판단이 필요한 부분만 적는다.

  ```sql
  -- 이슈 수와 차이 금액. ABS는 DECIMAL로 바꾼 뒤에 한다(BIGINT 최솟값의 ABS는 오류)
  SELECT issue_type, COALESCE(provider, 'NONE') AS provider, status, COUNT(*) AS cnt,
         SUM(ABS(CAST(difference AS DECIMAL(20, 0)))) AS diff
  FROM reconciliation_issue WHERE status IN ('WAITING', 'OPEN')
  GROUP BY issue_type, COALESCE(provider, 'NONE'), status;

  -- 최근 30일의 처리시간
  SELECT issue_type, status, COUNT(*) AS cnt, AVG(TIMESTAMPDIFF(MICROSECOND, opened_at, resolved_at)) / 1000000 AS avg_seconds
  FROM reconciliation_issue
  WHERE opened_at IS NOT NULL AND resolved_at >= :since AND status IN ('RESOLVED', 'CLOSED')
  GROUP BY issue_type, status;

  -- 가장 최근 대사
  SELECT status FROM settlement_job_run WHERE job_type = 'RECONCILE' ORDER BY id DESC LIMIT 1;
  ```

  `missing.days`는 `schedule.enabled()`일 때 `dueDays`에서 이미 있는 행의 날짜를 뺀 수다.

- [ ] **Step 7: 통과를 확인한다.** Step 5의 필터와 `--tests '*DailyChainWorkerTest' --tests '*ReconcileJobTest'` → PASS. 전체 실행 → 실패 0.

- [ ] **Step 8: 커밋.** `정산 이슈·스케줄·대사와 포인트의 상태를 지표로 낸다`

---

### Task 7: Prometheus 규칙, Grafana 대시보드, compose

설계 5.7의 집계 표, 5.10, 5.11. 완료 조건 M-16, M-17, M-18.

**Files:**
- Create: `monitoring/` 아래 전부
- Modify: `docker-compose.yml`
- Test: `ops/metrics/AlertRulesTest.java`, `ops/metrics/MonitoringNamesTest.java`

**Interfaces:**
- Consumes: Task 1~6의 지표 이름.

- [ ] **Step 1: 규칙 테스트를 쓴다(`monitoring/prometheus/tests/payment-lab.test.yml`).** 수집 간격 15초. `promtool`의 기본 시작 시각은 epoch 0이라 `time()`을 쓰는 규칙이 맞지 않으므로 테스트마다 `start_timestamp: 1767225600`을 준다(v3.13.1에서 동작 확인). 규칙마다 켜지는 경우와 켜지지 않는 경우를 하나씩 두고, 다음은 반드시 넣는다.

  | 경우 | 기대 |
  |---|---|
  | 5분 동안 승인 10·거절 90, `UNKNOWN`·`NOT_SENT` 0 | `AuthorizationFailureRatioHigh` 꺼짐 |
  | `APPROVED` 20 증가, 0이던 `UNKNOWN`이 한 간격에 10으로 뛰고 유지 | `AuthorizationFailureRatioHigh` 켜짐 |
  | 시도 10건 중 5건 `UNKNOWN` | 꺼짐(20건 미만) |
  | A의 연속 선점 실패가 40초 동안 3, 이어서 B가 40초 동안 3 | `RecoveryClaimFailing` 꺼짐 |
  | A의 연속 선점 실패가 75초 동안 3 이상 | 켜짐(`instance`가 A) |
  | 회로가 두 수집 사이에 열렸다가 HALF_OPEN이 됨(전이 카운터만 1 증가) | `CircuitOpened` 켜짐 |
  | 마지막 성공 시각이 0인 채 30초 / 2분 | `MetricsSnapshotStale` 꺼짐 / 켜짐 |
  | 한 번 성공한 뒤 시각이 멈춘 채 4분 45초 / 5분 15초 | `MetricsSnapshotStale` 꺼짐 / 켜짐(추가 유예 없음) |

- [ ] **Step 2: `AlertRulesTest`를 쓴다.** `prom/prometheus:v3.13.1` 컨테이너에 `monitoring/prometheus`를 복사하고 엔트리포인트를 `promtool`로 바꿔 `check config`, `check rules`, `test rules`를 차례로 돌린다. 종료 코드가 0이 아니면 출력과 함께 실패한다. 한 번 실행하고 끝나는 컨테이너이므로 `OneShotStartupCheckStrategy`를 쓴다.

- [ ] **Step 3: 실패를 확인한다.** `./gradlew --offline :test --tests '*AlertRulesTest'` → 규칙 파일이 없어 FAIL.

- [ ] **Step 4: `prometheus.yml`과 규칙을 쓴다.** `prometheus.yml`은 수집·평가 간격 15초, `rule_files: [rules/*.yml]`, `job_name: payment-lab`, `metrics_path: /actuator/prometheus`, 대상 `host.docker.internal:8081`이다. 규칙의 이름과 등급은 설계 5.10. 식은 다음과 같다.

  | 이름 | `expr` | `for` |
  |---|---|---|
  | `UnresolvedOver30Minutes` | `max by (task_type) (payment_recovery_unresolved_long) > 0` | — |
  | `RecoveryStuck` | `max by (task_type) (payment_recovery_overdue_age_max_seconds) > 60` | 2m |
  | `RecoveryClaimFailing` | `payment_recovery_claim_consecutive_failures >= 3` | 1m |
  | `RecoveryTaskParked` | `max by (task_type) (payment_recovery_tasks{state="PARKED"}) > 0` | — |
  | `CircuitOpened` | `sum by (instance, provider) (increase(payment_gateway_circuit_transitions_total{to="OPEN"}[5m])) > 0 or max by (instance, provider) (payment_gateway_circuit_state{state=~"OPEN\|FORCED_OPEN"}) == 1` | — |
  | `AuthorizationFailureRatioHigh` | 아래 | — |
  | `PaymentApiSlow` | `histogram_quantile(0.95, sum by (le) (rate(http_server_requests_seconds_bucket{method="POST",uri="/v1/payments"}[5m]))) > 0.5` | 5m |
  | `ConnectionPoolExhausted` | `hikaricp_connections_pending > 0` | 1m |
  | `ScheduleDayExpired` | `max(settlement_schedule_expired_recent) > 0` | — |
  | `ScheduleDayStuck` | `max(settlement_schedule_open_age_max_seconds) > 172800` | — |
  | `ScheduleDayMissing` | `max(settlement_schedule_missing_days) > 0` | 30m |
  | `SettlementCloseStuck` | `max(settlement_close_prepared_age_seconds) > 3600` | — |
  | `DepositOverdue` | `max by (issue_type, provider) (settlement_issues{issue_type=~"NOT_DEPOSITED\|DEPOSIT_SHORT",status="OPEN"}) > 0` | — |
  | `MetricsSnapshotStale` | `time() - (payment_metrics_snapshot_last_success_seconds > 0) > 300` | — |
  | `MetricsSnapshotStale` (같은 이름의 둘째 규칙) | `payment_metrics_snapshot_last_success_seconds == 0` | 1m |
  | `AppDown` | `up{job="payment-lab"} == 0` | 1m |

  ```promql
  # AuthorizationFailureRatioHigh. 거절(DECLINED)은 분자에 없다
  sum by (provider) (increase(payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL",result=~"UNKNOWN|NOT_SENT"}[5m]))
    / sum by (provider) (increase(payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL"}[5m])) > 0.2
  and sum by (provider) (increase(payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL"}[5m])) >= 20
  ```

  표의 `\|`는 표 표기이며 파일에는 `|`를 쓴다. `MetricsSnapshotStale`은 둘로 나눈다. 유예 1분은 한 번도 성공하지 못한 경우(기동 직후)에만 두고, 성공하다 멈춘 것은 설계대로 5분에 켠다. 알림마다 `summary`(무엇이 문제인지)와 `runbook`(README의 절 이름)을 한국어로 붙인다.

- [ ] **Step 5: 통과를 확인한다.** Step 3의 필터 → PASS.

- [ ] **Step 6: Grafana 설정과 compose를 쓴다.**
  - compose: `prometheus`(`prom/prometheus:v3.13.1`, `127.0.0.1:9090:9090`), `grafana`(`grafana/grafana:13.1.1`, `127.0.0.1:3000:3000`). 둘 다 `profiles: ["monitoring"]`, `monitoring/`을 `:ro`로 마운트, 컨테이너 이름은 `payment-lab-` 접두사. MySQL과 앱에 의존하지 않는다.
  - Grafana 환경 변수: `GF_AUTH_ANONYMOUS_ENABLED=true`, `GF_AUTH_ANONYMOUS_ORG_ROLE=Viewer`, `GF_AUTH_DISABLE_LOGIN_FORM=true`.
  - 데이터 소스 uid는 `prometheus`, 대시보드 uid는 `payment-lab`이고 화면에서 고칠 수 없게 둔다.
  - 확인: `docker compose config --services` → `mysql`, `mock-gateway-a`, `mock-gateway-b`뿐. `docker compose --profile monitoring config --services` → 다섯.

- [ ] **Step 7: 대시보드를 쓴다.** 배치는 설계 5.11의 그림, 변수는 `provider`와 `channel`(전체 포함). 합치는 방법은 설계 5.7의 표를 따른다. `provider`나 `channel` 태그가 있는 지표를 쓰는 패널은 모두 그 변수로 거르고(비율은 분자와 분모에 똑같이), 없는 지표에는 넣지 않는다. 계산이 필요한 패널의 식은 다음으로 고정한다.

  | 패널 | 식 |
  |---|---|
  | 켜진 알림 수 | `count(ALERTS{alertstate="firing"}) or vector(0)` |
  | 최초 결과 비율 | `sum by (result) (rate(payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL",provider=~"$provider",channel=~"$channel"}[5m])) / ignoring(result) group_left sum(rate(같은 선택자[5m]))` |
  | 최종 승인율(결제사·채널별) | `sum by (provider, channel) (increase(payment_attempt_results_total{operation="AUTHORIZE",result="APPROVED",provider=~"$provider",channel=~"$channel"}[1h])) / sum by (provider, channel) (increase(payment_attempt_results_total{operation="AUTHORIZE",result!="UNKNOWN",provider=~"$provider",channel=~"$channel"}[1h]))` |
  | 결제 API p50/p95/p99 | `histogram_quantile(q, sum by (le) (rate(http_server_requests_seconds_bucket{method="POST",uri="/v1/payments"}[5m])))`, 0.5초 기준선 |
  | 채널별 지연 p95 | `histogram_quantile(0.95, sum by (le, provider, channel) (rate(payment_attempt_call_seconds_bucket{provider=~"$provider",channel=~"$channel"}[5m])))` |
  | 타임아웃·실패 사유 | `sum by (provider, reason) (rate(payment_gateway_calls_seconds_count{reason!="NONE",provider=~"$provider"}[5m]))` |
  | 복구 소요 p50/p95 | `histogram_quantile(q, sum by (le) (increase(payment_recovery_duration_seconds_bucket{provider=~"$provider"}[1h])))` |
  | 행 잠금 대기 | `max(rate(mysql_row_lock_waits_total[5m]))`, `max(mysql_row_lock_current_waits)`. 설명에 "MySQL 서버 전체. 로컬에서는 Mock의 대기도 섞인다" |
  | 최근 대사 상태 | `settlement_reconcile_latest == 1`을 `instance`별로 |
  | 켜진 적이 없으면 비는 이슈 패널 | 식 끝에 `or vector(0)` |

- [ ] **Step 8: 이름과 태그 테스트를 쓴다(`MonitoringNamesTest`).** Task 1의 테스트와 같은 구성(`RANDOM_PORT`, `@AutoConfigureMetrics`). 결제(승인·거절·포인트 복합), 취소, 미확정 후 복구를 실행하고, 운영자 ID `op-metric-1`로 운영 API를 한 번 부르고, 이슈·스케줄·대사 행을 SQL로 넣고, `MetricsSnapshotRefresher.refresh`를 두 간격 모두 부른 뒤 수집한다.

  | 테스트 | 단언 |
  |---|---|
  | `everyReferencedMetricExists` | 규칙 YAML의 `expr`과 대시보드 JSON의 `expr`에서 `\b(payment\|settlement\|point\|mysql\|hikaricp\|http_server)_[a-z_]+\b`에 맞는 이름을 모으고 라벨 이름(`task_type` 등은 접두사가 달라 걸리지 않는다)을 뺀 전부가 수집 결과의 시계열 이름에 있다. 모은 이름이 20개 이상이다(정규식이 빗나가 비는 것을 막는다) |
  | `onlyKnownPrometheusOwnMetrics` | 위 접두사에 맞지 않는 지표는 `up`, `ALERTS`뿐이다 |
  | `noIdentifiersInTags` | 시나리오에서 쓴 주문 참조, 결제 ID가 든 값, 단말 ID `T-METRIC-1`, 회원 ID로 쓴 `987654321`, 운영자 ID `op-metric-1`, Mock이 준 외부 거래 ID, 비밀값 셋, 거절 코드가 수집 결과의 태그 값에 없다 |

- [ ] **Step 9: 통과를 확인한다.** `./gradlew --offline :test --tests 'com.paymentlab.ops.metrics.*'` → PASS.

- [ ] **Step 10: 커밋.** `알림 규칙과 로컬 대시보드를 더한다(compose monitoring 프로파일)`

---

### Task 8: 실제 실행 확인과 문서

설계 8장, 완료 조건 M-19, M-20.

**Files:**
- Modify: `README.md`, `docs/spec/decisions.md`

- [ ] **Step 1: 빈 볼륨에서 띄운다.** 개발용 볼륨을 건드리지 않도록 실행마다 고유한 compose 프로젝트 이름(`-p payment-lab-5b-<시각>`)을 쓴다. 띄우기 전에 `docker volume ls`로 그 이름의 볼륨이 없는 것을 확인한다. compose 파일의 `container_name`은 프로젝트 이름으로 나뉘지 않으므로, 다섯 서비스의 이름을 `payment-lab-5b-*`로 바꾸는 override 파일을 scratchpad에 만들어 `-f`로 함께 준다. 먼저 `docker ps -a`로 3306·8091·8092·9090·3000 포트와 이 이름들이 쓰이는지 본다. 쓰이고 있으면 그 컨테이너를 멈추거나 지우지 말고 사용자에게 묻는다. `bootJar`, compose(`--profile monitoring`), `bootRun` 순서로 띄운다. 채널 토큰과 `local` 프로파일은 README의 "로컬 실행"을 따른다. 빈 볼륨에는 주문이 없으므로 이 프로젝트의 MySQL 컨테이너(override한 이름)에 README의 `INSERT INTO orders`로 요청 수만큼 주문을 넣고, 요청마다 다른 `orderRef`와 `Idempotency-Key`를 쓴다.

- [ ] **Step 2: 확인한다.**

  | 확인 | 기대 |
  |---|---|
  | `curl -s 'http://127.0.0.1:9090/api/v1/targets'` | 대상 `payment-lab`이 `up` |
  | `curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/actuator/prometheus` | 404 |
  | 승인·거절·타임아웃(`mock-delay-<read timeout보다 긴 ms>`)을 한 건씩 보내고, Prometheus 쿼리로 `payment_gateway_calls_seconds_count{reason="RESPONSE_TIMEOUT"}`이 수집될 때까지 확인한 다음, 승인 10건·거절 3건·타임아웃 2건을 더 보낸다 | 다음 수집 뒤 Grafana의 결제·결제사 패널에 값이 있고 타임아웃이 `RESPONSE_TIMEOUT`으로 보인다. 화면을 저장한다. 먼저 한 건씩 보내는 것은 이 타이머가 처음 생길 때의 증가를 `rate`가 보지 못하기 때문이다 |
  | 마지막으로 앱을 내리고 `/api/v1/alerts`를 켜질 때까지 확인(최대 3분) | `AppDown` 켜짐 |

  끝나면 이번에 만든 이름의 compose 프로젝트만 `down -v`로 지운다.

- [ ] **Step 3: README를 고친다.** 설계 8장의 README 항목 전부. "지표와 알림 (Phase 5b)" 절에 실행법, 화면 주소, 지표 표(설계 5.9), 알림 15개의 대응 표(이름, 뜻, 먼저 볼 것), 리눅스의 `MANAGEMENT_SERVER_ADDRESS` 안내와 노출 주의, 정확한 건수의 SQL을 둔다.

  ```sql
  -- 카운터는 추이용이다. 정확한 건수는 원장에서 센다
  SELECT provider, operation, status, COUNT(*) FROM payment_attempt GROUP BY provider, operation, status;
  ```

  "배포 순서"에 V14 적용 전에 옛 앱을 내리는 안내, "복구 작업 점검"의 "지표 감시는 Phase 5 후속 후보다"를 새 지표 이름으로 고친다. 적은 명령은 Step 1의 환경에서 실제로 돌려 본 것만 둔다.

- [ ] **Step 4: `decisions.md`를 고친다.** "Phase 5b 지표 결정" 절(설계 8장), 136행의 `COMMUNICATION_ERROR` 설명과 `RESPONSE_TIMEOUT` 추가, 188·231·267·380·640·839·1049·1077행의 지표 이월에 해소 표시. 선점 실패 **행 식별**, 외부 발송, 10만 건 측정은 이월로 남긴다. 알려진 한계에 "`payment.gateway.calls`는 사유별로 미리 만들어 두지 않아, 어떤 사유가 처음 생긴 순간의 증가는 패널에 보이지 않는다(알림은 미리 만들어 둔 `payment.attempt.results`를 쓰므로 영향이 없다)"를 더한다. 고친 기존 테스트의 표, 설계·계획·구현의 리뷰 결과, 전체 실행 결과를 적는다.

- [ ] **Step 5: 전체를 돌린다.** 초기화 스크립트로 `:mock-gateway:test --rerun :test --rerun` → 실패 0, 오류 0. 건수를 `decisions.md`에 적는다.

- [ ] **Step 6: 커밋.** `Phase 5b 결정 기록과 README: 지표, 알림 대응, V14 안내`

- [ ] **Step 7: Codex 리뷰를 받는다(메인 스레드만).** 사용자 전역 규칙의 명령으로 구현과 문서를 리뷰받고, 타당한 지적을 고치고, 결과를 `decisions.md`에 더해 커밋한다.
