# Phase 2c 다중 결제사 라우팅과 Circuit Breaker 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Mock B를 붙이고, DB 정책 기반 라우팅·결제사별 Circuit Breaker·Bulkhead·연결 실패 우회로 장애 결제사를 피하되, 이미 보낸 거래는 원거래 결제사 조회로만 확정한다(T05).

**Architecture:** 라우팅 정책은 `gateway.routing`의 불변 스냅샷 캐시가 들고, TX1이 스냅샷 한 번으로 정책 버전과 후보 순서를 고정한다. 승인 호출은 결제사별 CB·Bulkhead 래퍼를 거치며, "보내지 않음"(`NotSent`)이면 결제 서비스가 TX2'에서 이전 시도를 NOT_SENT로 닫고 다음 결제사 시도를 SENDING + 복구 작업으로 연 뒤(한 트랜잭션) 다시 호출한다. 취소는 승인 원장 참조의 결제사 회로가 열려 있으면 TX1 안에서 503으로 롤백한다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, MySQL 9.7, Flyway, Resilience4j 2.x 코어(`resilience4j-circuitbreaker`, `resilience4j-bulkhead`, Spring Boot 스타터 아님), Testcontainers, JUnit 5, AssertJ, MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-20-phase2c-routing-design.md` (설계 리뷰 반영본, 커밋 `e0bf99c`). 각 Task는 해당 절을 함께 읽는다.

## Global Constraints

- 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- 결제 패키지(`com.paymentlab.payment`)는 `com.paymentlab.recovery`, `com.paymentlab.ops`를 import하지 않는다(`gateway`는 import 가능).
- 외부 호출 전에 SENDING 시도와 복구 작업이 커밋돼 있어야 한다. 결제사 호출 중에는 트랜잭션·DB 락을 잡지 않는다(`Propagation.NEVER` 진입점 유지).
- 락 순서 Payment → Leg → Attempt → recovery_task.
- 응답 timeout·연결 성립 후 실패는 절대 다른 결제사로 다시 보내지 않는다(Unknown → 조회).
- authToken·금액·외부 거래 ID·운영 토큰은 로그에 남기지 않는다. 설정 오류 메시지에는 속성 경로만 담고 값(URL)은 담지 않는다.
- 결제사 이름 `^[A-Za-z0-9_-]{1,16}$`, `CANCEL` 예약(기존 `GatewayProperties` 규칙).
- 정책 버전 `VARCHAR(32)`, 카드 유형 요청 값 `^[A-Z0-9_]{1,16}$`(`*` 금지), 기본 `GENERAL`.
- CB 기본값: 호출 수 윈도 20, 최소 호출 10, 장애율 50%, OPEN 30초, HALF_OPEN 허용 3, OPEN→HALF_OPEN 자동 전이 켬. Bulkhead 동시 20, 대기 0. 정책 갱신 30초.
- 설정 키: `payment.routing.refresh-interval`(30s), `payment.gateway.connect-failure-as-not-sent`(true), `payment.gateway.resilience.*`.
- 스케줄링(`@EnableScheduling`)은 `payment.recovery.enabled`와 무관하게 켜져 있어야 한다(정책 자동 갱신). 복구 작업자 등록만 그 설정을 따른다.
- 활성 시도 교체는 우회 전용 메서드로만 한다. 최초 지정(`assignActiveAttempt`)의 검사는 완화하지 않는다.
- 오류 코드 `PROVIDER_UNAVAILABLE` → HTTP 503.
- 시드 정책 버전 `2026-12-20.1`: `('*','*') → [A, B]`, `('PREMIUM','*') → [B, A]`.
- 시각은 DATETIME(6)·UTC. 테스트에서 시각을 넣을 때 `Timestamp.from` 금지(JVM 시간대 KST), UTC `LocalDateTime`을 쓴다.
- 테스트 대기는 고정 sleep 대신 조건 폴링(상한 5초 등).
- 빌드는 `./gradlew --offline`. 단 Task 5에서 Resilience4j를 처음 추가할 때 한 번은 온라인으로 의존성을 받는다.

## Review Focus

1. 우회 도중 같은 키 재요청(원 요청이 B 호출 대기 중) → 새 시도·새 호출 없이 현재 상태 202 PROCESSING. → Task 7 `sameKeyDuringFailoverReplaysCurrentState`.
2. TX2'(시도 교체 트랜잭션)가 DB 오류로 실패 → B 호출 0회, A 시도는 SENDING으로 남아 복구가 A 조회로 정리, 응답 202. → Task 7 `failoverTransactionFailureDoesNotCallNextProvider`.
3. 잘못된 `cardGroup`(소문자, `*`, 17자, 빈 문자열) → 400 `INVALID_REQUEST`, 결제 미생성. → Task 6 `invalidCardGroupIs400`.
4. 활성 정책이 없거나 `('*','*')`가 없거나 규칙에 미설정 결제사가 있는 DB로 기동 → 값 없는 메시지로 기동 실패. 운영 중 갱신이면 이전 스냅샷 유지. → Task 3 `startupFailsOn...`, `refreshFailureKeepsPreviousSnapshot`.
5. HALF_OPEN에서 허가된 호출이 정상 거절(Declined)만 받음 → 거절은 성공 집계라 CLOSED로 돌아간다. → Task 5 `declinesInHalfOpenCloseTheCircuit`.

---

### Task 1: Mock B와 테스트 기반

**Files:**
- Modify: `docker-compose.yml` (서비스 `mock-gateway-b`, 호스트 포트 8092, `MOCKPG_PROVIDER_ID: B`, `MOCKPG_DB_URL: jdbc:mysql://mysql:3306/mockpg_b?createDatabaseIfNotExist=true`)
- Modify: `src/main/resources/application.yml` (`local` 프로필 `payment.gateway.providers.B.base-url: http://localhost:8092`)
- Modify: `src/test/java/com/paymentlab/support/IntegrationTest.java` (B 컨테이너, `payment.gateway.providers.B.base-url` 등록, `mockGatewayBBaseUrl()`)
- Modify: `src/test/java/com/paymentlab/support/TestClockConfig.java` (B용 `MockGatewayClient` 빈, 한정자 `mockGatewayB`)
- Modify: 테스트마다 Mock을 리셋·시계 동기화하는 지점(`TestTime` 등): A와 B 모두
- Test: `src/test/java/com/paymentlab/support/MockGatewayBTest.java`

**Interfaces:**
- Produces: `IntegrationTest`에 `protected MockGatewayClient mockGatewayB`(`@Autowired @Qualifier("mockGatewayB")`), `static String mockGatewayBBaseUrl()`. 기존 `mockGateway`는 A 그대로.

- [ ] **Step 1: 실패 테스트** — `MockGatewayBTest extends IntegrationTest`

```java
@Test
void mockBIsSeparateProviderWithOwnRecords() {
    int status = mockGatewayB.authorizeStatus("req-b-1", 1000, "token", testTime.now());
    assertThat(status).isEqualTo(200);
    assertThat(mockGatewayB.stats().authorizeCalls()).isEqualTo(1);
    assertThat(mockGateway.stats().authorizeCalls()).isZero();   // A와 기록을 공유하지 않는다
}

@Test
void bothMocksAreResetBetweenTests() {
    assertThat(mockGatewayB.stats().authorizeCalls()).isZero();
}
```

- [ ] **Step 2: 실행해 실패 확인** — `./gradlew --offline :test --tests '*MockGatewayBTest'` → 컴파일 실패(`mockGatewayB` 없음).
- [ ] **Step 3: 구현** — B 컨테이너는 A와 같은 이미지·네트워크·관리 플래그(`MOCKPG_ADMIN_*`, `MOCKPG_AUTHORIZATION_WINDOW=5m`)를 쓰고 DB만 `mockpg_b`. B의 외부 거래 ID가 결제사 ID를 반영하는지 확인하고(현재 `providerId + "-C-"` 등) 반영 안 되는 곳이 있으면 Mock에서 고친다.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS. 이어서 `./gradlew --offline :test --rerun-tasks` 전체 통과(기존 테스트는 A만 쓴다).
- [ ] **Step 5: compose 검증** — `docker compose config -q` 성공.
- [ ] **Step 6: 커밋** — "Mock 결제사 B와 테스트 기반".

---

### Task 2: V5 스키마와 도메인

**Files:**
- Create: `src/main/resources/db/migration/V5__routing.sql`
- Create: `src/main/java/com/paymentlab/payment/domain/NotSentReason.java`
- Modify: `payment/domain/PaymentAttempt.java`, `payment/domain/Payment.java`, `payment/domain/FailureEvidence.java`, `payment/domain/PaymentLeg.java`(우회 전용 활성 시도 교체), `payment/application/AttemptResultApplier.java`, `payment/application/PaymentPreparation.java`(시그니처 변경 반영만), `payment/application/CancelPreparation.java`(시그니처 변경 반영만), `support/IntegrationTest.java`(비우는 테이블 목록에 정책 테이블은 넣지 않는다. 시드 유지)
- Test: `src/test/java/com/paymentlab/payment/domain/PaymentAttemptRoutingTest.java`, `src/test/java/com/paymentlab/payment/domain/PaymentLegFailoverTest.java`, `src/test/java/com/paymentlab/payment/infrastructure/RoutingSchemaTest.java`

**Interfaces:**
- Produces:
  - `enum NotSentReason { CONNECT_FAILED, CIRCUIT_OPEN, BULKHEAD_FULL, CONFIRMED_NOT_PROCESSED }` (payment.domain)
  - `FailureEvidence.ALL_ROUTES_NOT_SENT`
  - `PaymentAttempt.authorizeSending(long legId, int attemptNo, String provider, String merchantRequestId, Money amount, String routePolicyVersion, Instant now)` — `attemptNo ≥ 1`, `routePolicyVersion` 필수(공백 불가, 32자 이하)
  - `PaymentAttempt.markNotSent(NotSentReason reason, Instant now)` — 기존 `markNotSent(Instant)` 대체. WINDOWED·SENDING/UNKNOWN 규칙 유지
  - `PaymentAttempt.routePolicyVersion()`, `PaymentAttempt.notSentReason()`
  - `Payment.start(..., String cardGroup, Instant now)`에 cardGroup 추가, `Payment.cardGroup()`
  - `AttemptResultApplier.notSent(Payment, PaymentLeg, PaymentAttempt, Instant)`는 `CONFIRMED_NOT_PROCESSED`(2a 경로), 새 `AttemptResultApplier.allRoutesNotSent(Payment, PaymentLeg, PaymentAttempt, NotSentReason, Instant)`는 시도 NOT_SENT(사유) + Leg·Payment FAILED(`ALL_ROUTES_NOT_SENT`)
  - `AttemptResultApplier.closeForFailover(PaymentAttempt attempt, NotSentReason reason, Instant now)` — 시도만 NOT_SENT로 닫는다(Leg·Payment는 PROCESSING 유지). `reason`은 `CONNECT_FAILED`·`CIRCUIT_OPEN`·`BULKHEAD_FULL`만 허용(`CONFIRMED_NOT_PROCESSED`는 IllegalArgumentException)
  - `PaymentLeg.switchActiveAttemptForFailover(PaymentAttempt previous, PaymentAttempt next)` — 우회 전용 활성 시도 교체(계획 리뷰 P1-1). 기존 `assignActiveAttempt`는 "PROCESSING이고 활성 시도가 비었을 때만"이라 우회에 쓸 수 없고, 그 검사는 그대로 둔다. 교체 조건(모두 만족해야 하고, 하나라도 어긋나면 아무것도 바꾸지 않고 IllegalStateException): Leg PROCESSING, `activeAttemptId == previous.id()`, 두 시도 모두 이 Leg 소속·`AUTHORIZE`, `previous`가 NOT_SENT이고 사유가 `CONNECT_FAILED`·`CIRCUIT_OPEN`·`BULKHEAD_FULL` 중 하나, `next`가 SENDING
  - 취소 확정 미처리(`cancelNotProcessed`)는 `markNotSent(CONFIRMED_NOT_PROCESSED, now)`

**V5 내용** (설계 §5.2·5.3·5.4):
- `route_policy_version(version VARCHAR(32) PK, active BOOLEAN NOT NULL, created_at DATETIME(6) NOT NULL)` + 활성 행 최대 1개 강제(예: `active_marker` 생성 컬럼 `CASE WHEN active THEN 1 END` + UNIQUE).
- `route_policy_rule(id, version FK, card_group VARCHAR(16), channel VARCHAR(16), provider VARCHAR(16), priority INT, UNIQUE(version, card_group, channel, priority), UNIQUE(version, card_group, channel, provider))`.
- 시드 `2026-12-20.1` 활성, 규칙 `('*','*',A,1)`, `('*','*',B,2)`, `('PREMIUM','*',B,1)`, `('PREMIUM','*',A,2)`.
- `payment.card_group VARCHAR(16) NOT NULL DEFAULT 'GENERAL'`.
- `payment_attempt.route_policy_version VARCHAR(32) NULL`, `payment_attempt.not_sent_reason VARCHAR(32) NULL`, 기존 `status='NOT_SENT'` 행을 `CONFIRMED_NOT_PROCESSED`로 채운 뒤 `CHECK (status <> 'NOT_SENT' OR not_sent_reason IS NOT NULL)`.

- [ ] **Step 1: 실패 테스트**

```java
// PaymentAttemptRoutingTest (단위)
@Test void authorizeSendingKeepsAttemptNoAndPolicyVersion() {
    var a = PaymentAttempt.authorizeSending(1L, 2, "B", "req", Money.of(1000), "2026-12-20.1", NOW);
    assertThat(a.attemptNo()).isEqualTo(2);
    assertThat(a.routePolicyVersion()).isEqualTo("2026-12-20.1");
}
@Test void authorizeSendingRejectsBlankPolicyVersionAndZeroAttemptNo() { /* IllegalArgumentException 두 경우 */ }
@Test void markNotSentRecordsReason() {
    a.markNotSent(NotSentReason.CONNECT_FAILED, NOW);
    assertThat(a.status()).isEqualTo(AttemptStatus.NOT_SENT);
    assertThat(a.notSentReason()).isEqualTo(NotSentReason.CONNECT_FAILED);
}
@Test void closeForFailoverKeepsLegAndPaymentProcessing() { /* AttemptResultApplier, Payment·Leg PROCESSING 그대로 */ }
@Test void allRoutesNotSentFailsPaymentWithEvidence() { /* Payment FAILED, Leg FAILED */ }
@Test void closeForFailoverRejectsConfirmedNotProcessed() {}
// PaymentLeg 우회 교체 (계획 리뷰 P1-1)
@Test void switchActiveAttemptForFailoverReplacesActiveId() { /* #1 NOT_SENT(CONNECT_FAILED) → #2 SENDING, activeAttemptId = #2 */ }
@Test void switchRejectsWrongPreviousId() { /* activeAttemptId ≠ previous.id() → 예외, 활성 ID 불변 */ }
@Test void switchRejectsAttemptOfAnotherLeg() {}
@Test void switchRejectsPreviousNotClosedOrClosedByConfirmation() { /* previous SENDING 또는 CONFIRMED_NOT_PROCESSED → 예외 */ }
@Test void switchRejectsNextNotSending() {}
@Test void assignActiveAttemptStillRejectsSecondAssignment() { /* 기존 최초 지정 검사 유지 */ }

// RoutingSchemaTest extends IntegrationTest
@Test void seedPolicyIsActiveWithDefaultAndPremiumRules() { /* 행 4개, active 1개 */ }
@Test void secondActiveVersionIsRejected() { /* 두 번째 active=TRUE INSERT → DataIntegrityViolation */ }
@Test void notSentWithoutReasonIsRejected() { /* UPDATE status='NOT_SENT', not_sent_reason=NULL → 제약 위반 */ }
@Test void switchingActiveVersionInOneTransactionSucceeds() { /* 한 트랜잭션에서 기존 FALSE → 새 TRUE */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PaymentAttemptRoutingTest' --tests '*RoutingSchemaTest'` → 컴파일 실패.
- [ ] **Step 3: 구현** — 위 Interfaces와 V5. 이 Task에서 `PaymentPreparation`은 기존 동작을 유지하도록 `attemptNo=1`, `provider = default-provider`, `routePolicyVersion = "2026-12-20.1"` 상수로 임시 호출하고 cardGroup은 `"GENERAL"`(Task 6에서 라우터로 교체). 2a 복구의 NOT_SENT 경로는 `CONFIRMED_NOT_PROCESSED`를 넘긴다.
- [ ] **Step 4: 통과 확인** — 새 테스트 PASS, 전체 `:test --rerun-tasks` 통과.
- [ ] **Step 5: 커밋** — "V5 라우팅 스키마와 시도의 정책 버전·미전송 사유".

---

### Task 3: 라우팅 정책 스냅샷과 라우터

**Files:**
- Create: `src/main/java/com/paymentlab/gateway/routing/RoutePolicySnapshot.java`
- Create: `src/main/java/com/paymentlab/gateway/routing/RoutePolicyLoader.java` (JDBC 적재·검증)
- Create: `src/main/java/com/paymentlab/gateway/routing/RoutePolicyCache.java`
- Create: `src/main/java/com/paymentlab/gateway/routing/RoutingProperties.java` (`payment.routing.refresh-interval`, 기본 30s, 양수)
- Create: `src/main/java/com/paymentlab/shared/SchedulingConfig.java` — 무조건 `@EnableScheduling`(계획 리뷰 P2-1)
- Modify: `src/main/java/com/paymentlab/recovery/worker/RecoverySchedulingConfig.java` — `@EnableScheduling`을 빼고, `payment.recovery.enabled` 조건은 `RecoveryScheduler` 빈 등록에만 남긴다. 클래스 주석("@EnableScheduling은 여기에만 둔다")을 새 구조에 맞게 고친다
- Modify: `src/test/java/com/paymentlab/support/IntegrationTest.java` — 공용 테스트 속성에 `payment.routing.refresh-interval=1h`(테스트 중 배경 갱신이 끼어들지 않게. 정책을 바꾸는 테스트는 `reload()`를 직접 부른다)
- Test: `src/test/java/com/paymentlab/gateway/routing/RoutePolicySnapshotTest.java`(단위), `RoutePolicyCacheTest.java`(IntegrationTest), `RoutePolicyAutoRefreshTest.java`(IntegrationTest, 별도 컨텍스트)

**Interfaces:**
- Produces:
  - `record RoutePolicySnapshot(String version, Map<RuleKey, List<String>> rules)` — 불변(복사). `List<String> providersFor(String cardGroup, Channel channel)`: 일치 순서 `(cardGroup, channel)` → `(cardGroup, '*')` → `('*', channel)` → `('*','*')`, priority 오름차순.
  - `RoutePolicyCache`: `RoutePolicySnapshot current()`, `void reload()`(검증 실패 시 예외, 이전 스냅샷 유지), `@Scheduled` 주기 갱신은 실패를 잡아 ERROR 로그(버전·사유만). 기동 시(`@PostConstruct` 또는 `ApplicationRunner` 이전) 적재 실패는 기동 실패.
  - 적재: 활성 버전을 한 번 읽고 **그 버전 값으로** 규칙을 조회(활성 플래그 재조회 금지). 검증: 활성 1개, `('*','*')` 존재, 모든 provider가 `GatewayProperties.providers()`에 있음.

- [ ] **Step 1: 실패 테스트**

```java
// RoutePolicySnapshotTest
@Test void exactMatchWinsOverWildcards() { /* (PREMIUM,ONLINE)·(PREMIUM,*)·(*,ONLINE)·(*,*) 모두 있을 때 */ }
@Test void fallsBackInDocumentedOrder() { /* 각 단계 제거하며 다음 단계 선택 */ }
@Test void providersAreOrderedByPriority() {}
@Test void snapshotIsImmutable() { /* 원본 Map 변경이 스냅샷에 반영되지 않음 */ }

// RoutePolicyCacheTest extends IntegrationTest
@Test void loadsSeedPolicy() {
    assertThat(cache.current().version()).isEqualTo("2026-12-20.1");
    assertThat(cache.current().providersFor("GENERAL", Channel.ONLINE)).containsExactly("A", "B");
    assertThat(cache.current().providersFor("PREMIUM", Channel.ONLINE)).containsExactly("B", "A");
}
@Test void reloadSwitchesToNewActiveVersionAtomically() { /* 새 버전 삽입+전환 후 reload → 새 버전·새 규칙 */ }
@Test void refreshFailureKeepsPreviousSnapshot() { /* 활성 버전에서 ('*','*') 삭제 후 reload 예외, current() 그대로 */ }
@Test void startupFailsOnUnconfiguredProvider() { /* 규칙에 'ZZ' → loader 검증 예외, 메시지에 URL 등 값 없음 */ }
@Test void startupFailsWithoutActiveVersionOrDefaultRule() {}

// RoutePolicyAutoRefreshTest extends IntegrationTest
// @TestPropertySource(properties = {"payment.recovery.enabled=false", "payment.routing.refresh-interval=200ms"})
@Test void policyRefreshesAutomaticallyEvenWithRecoveryDisabled() {
    // RecoveryScheduler 빈이 없음을 확인한 뒤, SQL로 새 버전을 한 트랜잭션에서 활성화하고
    // reload()를 부르지 않은 채 cache.current().version()이 새 버전이 될 때까지 폴링(상한 5초). 끝나면 시드로 되돌린다
}
```
테스트가 정책 행을 바꾸면 끝에서 시드 상태로 되돌리고 `reload()`한다(다른 테스트와 공유 DB).

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests 'com.paymentlab.gateway.routing.*'` → 컴파일 실패.
- [ ] **Step 3: 구현** — `RuleKey(String cardGroup, String channel)`. 스냅샷 교체는 `AtomicReference` 또는 `volatile` 참조 한 번 대입.
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 전체 통과.
- [ ] **Step 5: 커밋** — "라우팅 정책 불변 스냅샷 캐시".

---

### Task 4: 어댑터의 "보내지 않음" 판정

**Files:**
- Create: `src/main/java/com/paymentlab/gateway/port/NotSentReason.java` — `enum { CONNECT_FAILED, CIRCUIT_OPEN, BULKHEAD_FULL }`
- Modify: `gateway/port/GatewayResult.java` — `record NotSent(NotSentReason reason) implements GatewayResult`
- Modify: `gateway/adapter/HttpPaymentGateway.java`, `gateway/adapter/GatewayProperties.java`(`boolean connectFailureAsNotSent`, 기본 true), `gateway/adapter/GatewayConfig.java`
- Modify: `payment/application/PaymentCompletion.java` — switch에 `NotSent` 분기(이 Task에서는 남은 후보 개념이 없으므로 FAILED. Task 7이 우회를 앞에 붙인다), 매핑 `gateway.port.NotSentReason` → `payment.domain.NotSentReason`. **이 분기는 같은 TX2에서 `allRoutesNotSent`와 `recovery.completeInquiry(attemptId, INQUIRE_AUTHORIZATION, now)`를 함께 실행한다**(계획 리뷰 P2-2: 작업이 PENDING으로 남으면 FAILED 결제가 복구 대상에 다시 잡힌다)
- Test: `src/test/java/com/paymentlab/payment/PaymentNotSentTest.java`(IntegrationTest)
- Test: `src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java`(기존 `connectionRefusedIsUnknown` 교체)

**Interfaces:**
- Produces: `GatewayResult.NotSent(NotSentReason reason)`. 조회·취소 결과 타입은 바꾸지 않는다.

- [ ] **Step 1: 실패 테스트** (기존 테스트 파일의 로컬 HTTP 서버 방식을 따른다)

```java
@Test void connectionRefusedIsNotSent() {
    // 바인드 후 닫은 포트
    assertThat(gateway.authorize(req)).isEqualTo(new GatewayResult.NotSent(NotSentReason.CONNECT_FAILED));
}
@Test void connectTimeoutIsNotSent() { /* 라우팅 불가 주소(예: 10.255.255.1) + 짧은 connect-timeout. 환경에서 불안정하면 HttpConnectTimeoutException을 던지는 클라이언트로 분류 함수 단위 테스트 */ }
@Test void responseTimeoutIsUnknown() { /* 서버가 응답을 늦춤 → Unknown */ }
@Test void connectionClosedAfterRequestIsUnknown() { /* 요청을 읽고 소켓을 닫는 서버 → Unknown */ }
@Test void connectFailureIsUnknownWhenDisabled() { /* connectFailureAsNotSent=false → 연결 거부도 Unknown */ }
@Test void postIsNotRetriedAutomatically() { /* 첫 연결에서 요청을 읽고 끊는 서버의 요청 수 = 1 */ }
@Test void inquiryAndCancelConnectFailuresAreUnchanged() { /* 조회는 Failed, 취소는 CancelResult.Unknown 그대로 */ }

// PaymentNotSentTest extends IntegrationTest (단일 후보 DEAD 정책, 계획 리뷰 P2-2)
@Test void notSentClosesInquiryTaskInSameTransaction() {
    // 201 FAILED, 시도 NOT_SENT(CONNECT_FAILED), 그 시도의 recovery_task DONE.
    // 시계를 lease 뒤로 옮기고 RecoveryWorker.runOnce() → 결제사 조회 0건(Mock 통계), 결제 FAILED 그대로
}
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*HttpPaymentGatewayTest' --tests '*PaymentNotSentTest'`. `PaymentNotSentTest`의 테스트 전용 결제사 `DEAD`(닫힌 포트)와 정책 삽입·복원 헬퍼는 Task 7·8·9가 재사용하므로 `support`에 둔다.
- [ ] **Step 3: 구현** — `RestClientException`의 원인 체인을 훑어 `HttpConnectTimeoutException`을 `HttpTimeoutException`보다 **먼저** 검사, `ConnectException`, `UnknownHostException`, `NoRouteToHostException`도 연결 전 실패로 본다. 플래그가 false면 Unknown(기존 사유 문자열).
- [ ] **Step 4: 통과 확인** — 같은 명령 PASS, 전체 통과.
- [ ] **Step 5: 커밋** — "승인 연결 실패를 보내지 않음으로 분류".

---

### Task 5: 결제사별 Circuit Breaker와 Bulkhead

**Files:**
- Modify: `build.gradle.kts` — `io.github.resilience4j:resilience4j-circuitbreaker`, `io.github.resilience4j:resilience4j-bulkhead`(같은 2.x 최신 안정판, 버전 한 곳에서 관리). 처음 한 번 온라인 빌드로 받는다.
- Create: `src/main/java/com/paymentlab/gateway/routing/ResilienceProperties.java` (`payment.gateway.resilience.*`, Global Constraints 기본값)
- Create: `src/main/java/com/paymentlab/gateway/routing/ProviderCircuits.java`
- Create: `src/main/java/com/paymentlab/gateway/adapter/ResilientPaymentGateway.java`
- Modify: `gateway/adapter/GatewayConfig.java` — 공개 `PaymentGateway` 빈을 `ResilientPaymentGateway(HttpPaymentGateway, ProviderCircuits)`로
- Test: `src/test/java/com/paymentlab/gateway/adapter/ResilientPaymentGatewayTest.java`(단위, 가짜 delegate, 짧은 OPEN 시간), `src/test/java/com/paymentlab/support/` 회로 초기화 훅

**Interfaces:**
- Produces:
  - `ProviderCircuits`: `boolean isOpen(String provider)`(OPEN 또는 FORCED_OPEN), `CircuitBreaker circuitBreaker(String provider)`, `Bulkhead bulkhead(String provider)`, `void resetAll()`(테스트용). 설정된 결제사마다 생성. 상태 전이 WARN 로그(provider, from, to).
  - `ResilientPaymentGateway implements PaymentGateway`: `authorize`만 보호. 순서: `tryAcquirePermission` 실패 → `NotSent(CIRCUIT_OPEN)`; Bulkhead `tryAcquirePermission` 실패 → CB `releasePermission()` 후 `NotSent(BULKHEAD_FULL)`; 호출 후 Bulkhead 해제, 결과 집계(Approved·Declined = onSuccess, Unknown·NotSent(CONNECT_FAILED) = onError, 예외는 onError 후 재던짐). `inquire`, `cancel`, `inquireCancellation`은 그대로 위임(집계 없음).
  - `IntegrationTest`가 테스트마다 `ProviderCircuits.resetAll()` 호출.

- [ ] **Step 1: 실패 테스트**

```java
@Test void unknownsOpenTheCircuitAndNextCallIsNotSent() { /* 10회 Unknown 후 다음 authorize → NotSent(CIRCUIT_OPEN), delegate 호출 수 10 */ }
@Test void declinesNeverOpenTheCircuit() { /* 20회 Declined → CLOSED */ }
@Test void connectFailuresCountAsFailures() {}
@Test void openTransitionsToHalfOpenWithoutTraffic() { /* OPEN 유지 200ms 설정, 폴링으로 HALF_OPEN 확인. FORCED_OPEN은 그대로 */ }
@Test void declinesInHalfOpenCloseTheCircuit() { /* Review Focus 5 */ }
@Test void halfOpenPermitsExhaustedIsCircuitOpenAndNotRecorded() { /* 허용 3건 진행 중(delegate 블록) 4번째 → NotSent(CIRCUIT_OPEN), 실패 수 불변 */ }
@Test void bulkheadFullReleasesCircuitPermission() { /* HALF_OPEN에서 bulkhead 0 설정 → NotSent(BULKHEAD_FULL), 이후 허용 3건 그대로 사용 가능 */ }
@Test void inquiryAndCancelBypassAndAreNotRecorded() { /* OPEN에서도 delegate 호출, 집계 변화 없음 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew :test --tests '*ResilientPaymentGatewayTest'`(첫 실행은 온라인).
- [ ] **Step 3: 구현** — CB 설정: `slidingWindowType(COUNT_BASED)`, `slidingWindowSize(20)`, `minimumNumberOfCalls(10)`, `failureRateThreshold(50)`, `waitDurationInOpenState(30s)`, `permittedNumberOfCallsInHalfOpenState(3)`, `automaticTransitionFromOpenToHalfOpenEnabled(true)`. 결과 기반 집계는 `onSuccess/onError`(duration 포함)로 직접 기록한다.
- [ ] **Step 4: 통과 확인** — PASS, 전체 `./gradlew --offline :test --rerun-tasks` 통과.
- [ ] **Step 5: 커밋** — "결제사별 Circuit Breaker와 Bulkhead".

---

### Task 6: 카드 유형과 TX1 라우팅, 503

**Files:**
- Modify: `payment/api/PaymentRequest.java`(선택 `cardGroup`, `@Pattern("^[A-Z0-9_]{1,16}$")`), `payment/api/PaymentController.java`, `payment/application/PayCommand.java`(`String cardGroup`, null이면 `GENERAL`)
- Modify: `shared/idempotency/PayloadHasher.java` — `hash(String orderRef, Channel channel, List<LegSpec> legs, String cardGroup)`: `GENERAL`이면 기존 문자열 그대로, 아니면 끝에 `|CG:<cardGroup>` 추가
- Create: `src/main/java/com/paymentlab/gateway/routing/Router.java`
- Modify: `payment/application/PaymentPreparation.java`, `payment/application/PreparedPayment.java`
- Modify: `payment/domain/PaymentErrorCode.java`(`PROVIDER_UNAVAILABLE`), `payment/api/PaymentErrorHandler.java`(503, 메시지 "결제사를 사용할 수 없습니다")
- Remove 사용처: `GatewayProperties.defaultProvider`를 결제 흐름에서 더는 쓰지 않는다(설정 키는 남겨도 되지만 기동 검증은 정책 검증으로 대체)
- Test: `src/test/java/com/paymentlab/payment/PaymentRoutingTest.java`, `PayloadHasherTest` 보강

**Interfaces:**
- Consumes: `RoutePolicyCache.current()`, `ProviderCircuits.isOpen(String)`, `PaymentAttempt.authorizeSending(...)`(Task 2)
- Produces:
  - `record RouteDecision(String policyVersion, List<String> candidates)` (gateway.routing), `Router.route(String cardGroup, Channel channel)`: 스냅샷 한 번 읽고 `providersFor` 중 `!isOpen` 인 것만, 순서 유지. 빈 목록 허용.
  - `PreparedPayment(long paymentId, boolean ownedByCaller, Long attemptId, AuthorizationRequest request, String policyVersion, List<String> remainingProviders)` — `remainingProviders`는 후보 중 첫 번째를 뺀 나머지(재생이면 빈 목록).
  - TX1 순서(설계 §5.7): 주문 잠금 → 멱등 조회(재생) → 검증 → 활성 결제 검사 → `router.route` → 빈 목록이면 `PaymentException(PROVIDER_UNAVAILABLE)`(TX1 롤백) → 시도#1(candidates[0], policyVersion).

- [ ] **Step 1: 실패 테스트**

```java
@Test void premiumCardGoesToBFirst() { /* cardGroup=PREMIUM → 201 PAID, 시도 provider B, route_policy_version '2026-12-20.1', payment.card_group 'PREMIUM', Mock B 승인 1 */ }
@Test void defaultCardGoesToA() { /* cardGroup 생략 → A, card_group GENERAL */ }
@Test void openCircuitIsSkippedAtTx1() { /* A FORCED_OPEN → B로 1회 시도, Mock A 0 */ }
@Test void allCircuitsOpenIs503AndNothingSaved() { /* A·B FORCED_OPEN → 503 PROVIDER_UNAVAILABLE, payment·idempotency_request 0행, 같은 키 재요청은 회로 복구 후 정상 */ }
@Test void replayAndValidationWinOver503() { /* PAID 결제 같은 키 재요청 200, 없는 주문 404, 활성 결제 409 — 모두 A·B OPEN 상태에서 */ }
@Test void invalidCardGroupIs400() { /* "premium", "*", 17자, "" → 400 INVALID_REQUEST, 결제 0행 (Review Focus 3) */ }
@Test void cardGroupChangesIdempotencyHash() { /* 같은 키 + 다른 cardGroup → 409 IDEMPOTENCY_KEY_REUSED; 생략과 GENERAL 명시는 같은 요청 */ }
// PayloadHasherTest
@Test void generalHashEqualsLegacyHash() { assertThat(hash(o,c,legs,"GENERAL")).isEqualTo(<2c 이전 hash(o,c,legs) 고정값>); }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PaymentRoutingTest' --tests '*PayloadHasherTest'`.
- [ ] **Step 3: 구현** — 위 Interfaces. `PaymentService`는 이 Task에서 `remainingProviders`를 쓰지 않는다(Task 7).
- [ ] **Step 4: 통과 확인** — PASS, 전체 통과(기존 결제 테스트는 시드 정책상 A 우선이라 그대로).
- [ ] **Step 5: 커밋** — "카드 유형 기반 라우팅과 결제사 없음 503".

---

### Task 7: 같은 결제 안의 결제사 우회(TX2')

**Files:**
- Modify: `payment/application/PaymentService.java`(우회 루프), `payment/application/PaymentCompletion.java`(`failover`, NotSent 처리)
- Create: `src/main/java/com/paymentlab/payment/application/FailoverStart.java`(record)
- Create: `src/main/java/com/paymentlab/payment/application/InquiryTaskLease.java` — `record InquiryTaskLease(InquiryTaskState state, Instant leaseUntil)`
- Modify: `payment/application/RecoveryScheduling.java`(포트에 `lockInquiryLease` 추가), `recovery/application/RecoveryTaskService.java`(구현), 필요 시 `recovery/domain/RecoveryTask.java`(`leaseUntil()` 읽기)
- Test: `src/test/java/com/paymentlab/payment/PaymentFailoverTest.java`, `src/test/java/com/paymentlab/payment/PaymentFailoverDisabledTest.java`(별도 컨텍스트), `src/test/java/com/paymentlab/recovery/application/RecoveryTaskServiceLeaseTest.java`

**Interfaces:**
- Consumes: `PreparedPayment.remainingProviders/policyVersion`, `AttemptLocker.lockAndVerify`, `AttemptResultApplier.closeForFailover/allRoutesNotSent`, `ProviderCircuits.isOpen`, `RecoveryScheduling.scheduleInquiry/completeInquiry`
- Produces:
  - `RecoveryScheduling.lockInquiryLease(long attemptId, String taskType)` → `InquiryTaskLease` — 작업 행을 잠그고(`FOR UPDATE`) 상태와 `leaseUntil`을 돌려준다(계획 리뷰 P1-2). 기존 `lockInquiry`는 상태만 주고 작업자가 선점해도 PENDING이라 선점을 판별할 수 없다. recovery 쪽 `RecoveryTaskService`가 구현하고, 결제 패키지는 포트만 안다.
  - `PaymentCompletion.failover(long attemptId, NotSentReason reason, String nextProvider, String policyVersion)` → `Optional<FailoverStart>`; `record FailoverStart(long attemptId, String merchantRequestId, Instant createdAt)`. 한 트랜잭션(READ_COMMITTED):
    1. `lockAndVerify`(Payment → Leg → Attempt → 작업 잠금, SENDING·활성 시도 검사). 빈 결과(DONE·이미 처리)면 `Optional.empty()`.
    2. `lockInquiryLease`로 같은 작업 행의 상태·lease를 읽는다. **우회 조건: `PENDING`이고 `leaseUntil == null || leaseUntil.isBefore(now)`**. 기존 `claim`과 같은 경계라 `leaseUntil == now`는 유효한 선점으로 보고 우회하지 않는다. `PARKED`, `DONE`, 유효한 선점이면 아무것도 바꾸지 않고 `Optional.empty()`(복구가 조회로 정리한다). 기존 승인·취소 TX2의 PARKED 처리 규칙은 건드리지 않는다.
    3. 이전 시도 `closeForFailover(reason)` + `completeInquiry` → 새 시도 `authorizeSending(legId, maxAttemptNo(AUTHORIZE)+1, nextProvider, UUID, amount, policyVersion, now)` 저장 + `scheduleInquiry(새 시도 id, INQUIRE_AUTHORIZATION, leaseUntil, now)` + `leg.switchActiveAttemptForFailover(이전, 새)`(Task 2, 계획 리뷰 P1-1).
    4. INFO 로그 `결제사 우회`(paymentId, 이전·다음 attemptId, fromProvider, toProvider, reason).
  - `PaymentCompletion.applyResult`의 `NotSent` 분기: Task 4의 `allRoutesNotSent` + `completeInquiry`(같은 TX2) 그대로. 남은 후보가 없을 때만 호출된다.
  - `PaymentService.pay` 루프(설계 §5.7): 결과가 `NotSent`이고 `remainingProviders` 중 **지금 OPEN이 아닌** 다음 결제사가 있으면 `failover` → 성공 시 같은 authToken으로 새 `AuthorizationRequest(nextProvider, merchantRequestId, amount, authToken, createdAt)` 호출, `Optional.empty()`면 루프 종료 후 현재 상태 응답. 아니면 `applyResult`. `failover`의 예외는 기존 catch와 같이 로그 후 현재 상태 응답(다음 결제사 호출 없음).
  - 선점 판정에 필요하면 `RecoveryScheduling`에 읽기 메서드를 추가하되 결제 패키지 쪽 포트에만 둔다(recovery import 금지).

- [ ] **Step 1: 실패 테스트** (A 연결 거부는 테스트 전용 결제사 `DEAD`를 닫힌 포트로 설정하고, 테스트 정책 버전 `('*','*') → [DEAD, B]`를 넣어 활성화·reload, 끝나면 시드로 복원)

```java
@Test void connectFailureFailsOverToNextProviderInSamePayment() {
    // 201 PAID, 시도 #1 DEAD NOT_SENT(CONNECT_FAILED), #2 B SUCCEEDED, 두 시도 route_policy_version 같음,
    // #1 복구 작업 DONE, AUTH 원장 1, leg.active_attempt_id = #2, Mock B 승인 1
}
@Test void failoverCommitsAllChangesBeforeCallingNextProvider() {
    // 계획 리뷰 P1-1: B 호출 직전(훅에서 붙잡음) 별도 트랜잭션으로 읽어
    // #1 NOT_SENT + 작업 DONE, #2 SENDING + 작업 PENDING, leg.active_attempt_id = #2 가 함께 커밋됐는지 확인
}
@Test void responseTimeoutNeverFailsOver() { /* 정책 [A, B], A 지연 토큰 > read-timeout → 202 UNKNOWN, Mock B 승인 0 */ }
@Test void allCandidatesNotSentFailsPayment() { /* [DEAD, DEAD2] → 201 FAILED, 마지막 시도 NOT_SENT, 주문 활성 결제 해제, 같은 키 FAILED 재생, 새 키 재결제 가능 */ }
@Test void connectFailureWithoutRemainingCandidateFailsPayment() { /* [DEAD]만 → 201 FAILED */ }
// 계획 리뷰 P1-2: 차단되면 #1 SENDING·작업 상태 그대로, 새 시도 0, B 호출 0, 응답 202
@Test void claimedTaskBlocksFailover() { /* failover 직전 작업에 leaseUntil > now 선점 주입 */ }
@Test void leaseEndingExactlyNowStillBlocksFailover() { /* leaseUntil == now */ }
@Test void expiredLeaseAllowsFailover() { /* leaseUntil < now → 우회 진행 */ }
@Test void parkedTaskBlocksFailover() { /* state = PARKED */ }
@Test void failoverTransactionFailureDoesNotCallNextProvider() { /* TX2' 안에서 예외 주입 → B 호출 0, #1 SENDING, 202 (Review Focus 2) */ }
@Test void sameKeyDuringFailoverReplaysCurrentState() { /* B 호출을 붙잡은 동안 같은 키 → 202 PROCESSING, 시도 수 2 그대로 (Review Focus 1) */ }
@Test void crashBetweenFailoverAndSecondCallIsRecoveredByInquiry() { /* #2 SENDING에서 중단 → 복구가 B 조회 → 기한 후 NOT_PROCESSED → FAILED, 이중 승인 0 */ }
@Test void policySwitchDuringFailoverKeepsOriginalVersion() { /* #1 이후 활성 정책 교체 → #2도 구버전·기존 후보 순서, 이후 새 결제는 새 버전 (설계 리뷰 P2) */ }
@Test void bulkheadFullOnAllCandidatesIs201FailedWithoutExternalCalls() { /* 설계 리뷰 P2-1 */ }
@Test void exhaustingCandidatesClosesEveryInquiryTask() {
    // 계획 리뷰 P2-2: [DEAD, DEAD2] 소진 → 응답 직후 두 시도의 작업 모두 DONE,
    // 시계를 lease 뒤로 옮겨 runOnce() → 조회 0건, 결제 FAILED 그대로
}

// RecoveryTaskServiceLeaseTest extends IntegrationTest
@Test void lockInquiryLeaseReturnsStateAndLease() { /* 선점 전 null, 선점 후 leaseUntil, PARKED·DONE 상태 */ }

// PaymentFailoverDisabledTest extends IntegrationTest (계획 리뷰 P2-3)
// @TestPropertySource(properties = "payment.gateway.connect-failure-as-not-sent=false"), 정책 [DEAD, B]
@Test void connectFailureIsUnknownAndNotFailedOverWhenDisabled() {
    // 202 UNKNOWN, DEAD 시도 1건 UNKNOWN, 그 작업 PENDING, 시도 수 1, Mock B 승인 0
}
@Test void circuitAndBulkheadRejectionsStillFailOverWhenDisabled() {
    // DEAD 대신 A를 FORCED_OPEN([A, B]) → B로 201 PAID / A Bulkhead 0 설정 → B로 201 PAID
}
```
붙잡기·예외 주입은 기존 2b의 훅 방식(`CancelHooks`, `StoreHooks` 등)과 같은 테스트 전용 빈으로 한다.

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*PaymentFailoverTest' --tests '*PaymentFailoverDisabledTest' --tests '*RecoveryTaskServiceLeaseTest'`.
- [ ] **Step 3: 구현** — 위 Interfaces.
- [ ] **Step 4: 통과 확인** — PASS, 전체 통과, 인수·동시성 테스트(`*AcceptanceTest`) 3회 반복 통과.
- [ ] **Step 5: 커밋** — "연결 실패 시 같은 결제 안에서 다음 결제사로 우회".

---

### Task 8: 원거래 결제사 회로가 열린 취소 503

**Files:**
- Modify: `payment/application/CancelPreparation.java`
- Test: `src/test/java/com/paymentlab/payment/CancelCircuitTest.java`

**Interfaces:**
- Consumes: `ProviderCircuits.isOpen`, 기존 `findAuthorizationReferenceByLegId`
- 규칙(설계 §5.8): 멱등 재생·상태 판정 뒤, Leg 잠금과 `AuthorizationReference` 조회 뒤, 취소 시도 생성 **전**에 `isOpen(reference.provider())`이면 `PaymentException(PROVIDER_UNAVAILABLE)`(TX1 롤백). 활성 시도로 결제사를 정하지 않는다.

- [ ] **Step 1: 실패 테스트**

```java
@Test void cancelIs503WhenOriginalProviderCircuitOpen() { /* A로 PAID → A FORCED_OPEN → 취소 503, 결제 PAID, 취소 시도 0, 멱등 행 0 */ }
@Test void sameKeyCancelSucceedsAfterCircuitRecovers() { /* 위 이후 resetAll → 같은 키 200 CANCELED */ }
@Test void cancelGoesToOriginalProviderAfterFailover() { /* DEAD→B로 PAID → 취소는 B에, Mock A 취소 0 (설계 리뷰 P1) */ }
@Test void retryAfterCancelNotProcessedUsesAuthorizationReference() { /* 취소 확정 미처리로 PAID 복귀(활성 시도=취소 NOT_SENT) → 원승인 결제사 OPEN이면 새 키 취소 503·새 시도 0, 회복 후 같은 키 취소 성공 (설계 리뷰 P1-2) */ }
@Test void halfOpenAllowsCancelWithoutUsingPermits() { /* HALF_OPEN에서 취소 진행, CB 허용 수 불변 */ }
@Test void replayAndStateErrorsWinOver503() { /* OPEN에서 CANCELED 재요청은 재생, UNKNOWN 결제 취소는 409 */ }
```

- [ ] **Step 2: 실패 확인** — `./gradlew --offline :test --tests '*CancelCircuitTest'`.
- [ ] **Step 3: 구현**.
- [ ] **Step 4: 통과 확인** — PASS, 전체 통과.
- [ ] **Step 5: 커밋** — "원거래 결제사 회로가 열린 취소는 접수 전 503".

---

### Task 9: T05 인수 테스트와 문서

**Files:**
- Create: `src/test/java/com/paymentlab/acceptance/RoutingAcceptanceTest.java`
- Modify: `README.md`(설계 §7 항목), `docs/spec/decisions.md`("Phase 2c 라우팅 결정" 절: §8 사용자 결정·설계자 판단·운영 전제)

**Interfaces:**
- Consumes: 앞 Task 전부. 자동 전이 테스트는 테스트 설정의 OPEN 유지 시간을 짧게(예: 1초) 두는 별도 컨텍스트에서 실제 실패 누적으로 OPEN을 만든다(FORCED_OPEN 금지).

- [ ] **Step 1: 인수 테스트** — 설계 §6 T05 1~5와 "설계 리뷰 추가 시나리오" 중 앞 Task에 없는 것:

```java
@Test void t05_newPaymentGoesToBWhileAOpen() {}            // §6-1: Mock A 0, B 1, AUTH 1, 정책 버전 기록
@Test void t05_alreadySentToAIsResolvedByInquiringA() {}   // §6-2: A timeout → UNKNOWN → A OPEN → 복구가 A 조회 → PAID, B 승인 0
@Test void t05_connectRefusedVsResponseTimeout() {}       // §6-3·4 대비
@Test void t05_allOpenIs503ThenRecoversWithoutManualReset() {} // §6-5 + 리뷰: 유지 시간 경과 후 같은 키 승인
@Test void openRecoversToClosedThroughHalfOpenWithoutTraffic() {} // 리뷰 P1: 실패 누적 OPEN → 자동 HALF_OPEN → 승인 3건 → CLOSED
@Test void failoverThenBResponseLostIsRecoveredFromBOnly() {}   // 리뷰 P1: DEAD→B, B 응답 유실 → 202, 조회는 B에만, PAID, AUTH 1
@Test void halfOpenPermitsExhaustedOnAllCandidates() {}    // 리뷰 P2: 외부 승인 0, 201 FAILED, 집계 제외, 진행 건 완료로 CLOSED
```

- [ ] **Step 2: 실행** — `./gradlew --offline :test --tests '*RoutingAcceptanceTest' --rerun-tasks` PASS. 실패하면 원인 Task로 돌아가 고친다(테스트를 약화하지 않는다).
- [ ] **Step 3: 문서** — README: 정책 구조·일치 순서·변경 절차(한 트랜잭션 전환, 최대 30초, 진행 중 결제는 구버전), CB·Bulkhead 기본값과 집계 기준, 자동 전이와 HALF_OPEN 동작, 직접 연결 전제와 `connect-failure-as-not-sent`, 503 두 경우와 201 FAILED 차이, Mock B compose. decisions.md: 설계 §8 그대로 요약.
- [ ] **Step 4: 검증** — `./gradlew --offline clean build` 통과, 인수·동시성 테스트(`*AcceptanceTest`) `--rerun-tasks` 5회 반복 통과, `git diff --check`, 결제 패키지 → recovery/ops import 0건.
- [ ] **Step 5: 커밋** — "T05 라우팅 장애 인수 테스트와 Phase 2c 운영 문서".
