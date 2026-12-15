# Phase 1 결제 코어 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 카드 단일 결제의 생성·조회 API를 만들고, 승인/거절/미확정 처리와 멱등 요청·주문 중복 차단(T01, T02)을 실제 MySQL과 별도 프로세스 Mock Gateway로 검증한다.

**Architecture:** 하나의 Spring Boot 앱 안에서 `payment`(의도·Leg·Attempt·확정 원장), `order`(금액 원천 Stub), `gateway`(포트·HTTP 어댑터), `shared.idempotency`를 나눈다. 결제는 TX1(주문 잠금·멱등 확인·Attempt를 SENDING으로 기록) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영) 순서로 처리한다(PDF p.8). Mock Gateway는 별도 Gradle 서브프로젝트이고 테스트에서는 Testcontainers 컨테이너로 띄운다.

**Tech Stack:** Java 21, Spring Boot 4.2.0(webmvc, data-jpa, validation, flyway), MySQL 9.7, Flyway, Spring `RestClient`(JDK HttpClient), Testcontainers 2.0.5, JUnit 5, AssertJ

**Spec:** `/Users/choeseongang/Downloads/올리브영_통합결제플랫폼_아키텍처_제안서.pdf` (p.3~8, p.10, p.18) + `docs/spec/decisions.md` (수치와 확정 결정). PDF 텍스트 추출은 숫자가 빠지므로 숫자는 `decisions.md`를 따른다.

## Global Constraints

- 코드 주석·문서·커밋 메시지는 한국어, 식별자는 영어. 모든 커밋 메시지 마지막 줄: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`
- Spring Boot 4.x API를 쓴다. 3.x 블로그 예제와 이름이 다른 경우가 많으니(예: `spring-boot-starter-webmvc`, `spring-boot-starter-webmvc-test`, Testcontainers 2.x의 `org.testcontainers.mysql.MySQLContainer`) 의존성·애너테이션은 Context7 또는 Maven Central로 확인한다. Lombok 금지.
- API 경로 접두사 `/v1`. 금액은 코드에서 값 타입 `com.paymentlab.shared.money.Money`(내부 `long`, 원 단위, 0 이상)로만 다루고 DB는 `BIGINT`. 금액에 `BigDecimal`·`double`을 쓰지 않는다(비율 계산은 Phase 4에서 `BigDecimal`). 통화는 `KRW`만. 시각은 `Instant`, DB `DATETIME(6)` UTC.
- 경계 규칙: HTTP 요청 DTO는 `long` + Bean Validation으로 받아 컨트롤러에서 `Money`로 바꾼다. 도메인·애플리케이션·게이트웨이 포트의 금액은 모두 `Money`다. 응답 JSON에서 `Money`는 숫자 하나(`80000`)로 직렬화된다.
- 스키마는 Flyway만 바꾼다(`ddl-auto: validate`). 이미 있는 `V1__init.sql`은 건드리지 않고 `V2`부터 추가한다.
- 외부 결제사 호출은 DB 트랜잭션 밖에서 한다. 호출 중 DB 락을 들고 있지 않는다 (PDF p.8).
- 결제사 응답 중 Task 4의 HTTP 상태·요청 ID·필드 검증을 통과한 `APPROVED`/`DECLINED`만 확정 결과다. timeout·연결 실패·모든 4xx/5xx·해석 불가 본문은 `UNKNOWN`이다. `UNKNOWN`을 `FAILED`로 바꾸지 않는다 (PDF p.6, p.7).
- 결제사 timeout: connect 300ms, read 2s (PDF p.10).
- `authToken`은 저장·로그·`toString`에 원문으로 남기지 않는다. 앱과 Mock의 요청 DTO, 중첩 객체도 마스킹하고 HTTP 본문·검증 오류의 rejected value를 로그나 오류 응답에 넣지 않는다 (PDF p.6, p.17).
- 응답 코드: 새 결제가 최종 상태(PAID/FAILED)면 201, 비최종(PROCESSING/UNKNOWN)이면 202, 같은 Idempotency-Key 재요청은 최종이면 200·비최종이면 202, 같은 키에 다른 내용은 409 (`decisions.md`).
- Phase 1은 CARD 단일 Leg만 받는다. POINT·복합결제·취소·복구 작업자·라우팅·Circuit Breaker는 Phase 2~3 범위다. 인증/소유권 검사도 Phase 1 범위 밖이다.
- 빌드 명령은 항상 프로젝트 루트(`/Users/choeseongang/IdeaProjects/payment-lab`)에서 `./gradlew`로 실행한다. Docker가 실행 중이어야 한다.

## Review Focus

1. **결제사가 5xx·4xx·연결 거부·이상한 본문을 돌려줄 때** → 결제는 `UNKNOWN`(202)이고 `FAILED`가 되면 안 된다. Task 4 `HttpPaymentGatewayTest`가 고정한다.
2. **결제사가 승인한 뒤 응답이 read timeout을 넘길 때** → `UNKNOWN` 202, 원장 0건. Mock에는 승인 1건이 남는다(Phase 2 복구의 출발점). Task 5 `unknownWhenGatewayResponseTimesOut`가 고정한다.
3. **금액 합계 불일치·0원·음수·POINT 수단** → 4xx를 돌려주고 결제 행 0건, 결제사 호출 0건. Task 5와 Task 6이 고정한다.
4. **같은 주문을 다시 결제할 때** → 앞 결제가 FAILED면 새 결제를 허용하고, PAID나 UNKNOWN이면 409. Task 5가 고정한다.
5. **결제사 호출이 트랜잭션 안에서 일어나는 회귀** → 호출 시점에 활성 트랜잭션이 없어야 한다. Task 5 `gatewayIsCalledOutsideTransaction`이 고정한다.

---

## 파일 구조

```
settings.gradle.kts                      # include("mock-gateway") 추가
build.gradle.kts                         # 테스트가 mock-gateway bootJar에 의존
docker-compose.yml                       # mock-gateway-a 서비스 추가
mock-gateway/
  build.gradle.kts, Dockerfile
  src/main/java/com/mockpg/...           # Mock 결제사 (com.paymentlab 밖 패키지)
src/main/resources/db/migration/V2__payment_core.sql
src/main/java/com/paymentlab/
  shared/Channel.java
  shared/money/{Money, MoneyConverter}.java
  shared/idempotency/{IdempotencyRequest, IdempotencyRequestRepository, PayloadHasher}.java
  order/{OrderStub, OrderStubRepository}.java
  payment/domain/{Payment, PaymentLeg, PaymentAttempt, PaymentEntry, LegSpec,
                  PaymentStatus, LegStatus, AttemptStatus, PaymentMethod,
                  PaymentException, PaymentErrorCode}.java
  payment/infrastructure/{PaymentRepository, PaymentLegRepository,
                          PaymentAttemptRepository, PaymentEntryRepository}.java
  payment/application/{PayCommand, PreparedPayment, PaymentPreparation,
                       PaymentCompletion, PaymentService, PayOutcome,
                       PaymentQuery, PaymentView, LegView}.java
  payment/api/{PaymentController, PaymentRequest, LegRequest, PaymentErrorHandler}.java
  gateway/port/{PaymentGateway, AuthorizationRequest, GatewayResult}.java
  gateway/adapter/{HttpPaymentGateway, GatewayProperties, GatewayConfig}.java
src/test/java/com/paymentlab/
  support/{IntegrationTest, MockGatewayClient, TestOrders}.java
  ...각 Task의 테스트
```

---

### Task 1: Mock Gateway 서브프로젝트

PDF p.6의 Mock Gateway 계약 중 Phase 1에 필요한 승인(`authorize`)만 만든다. 조회·취소·장애 주입은 Phase 2에서 추가한다.

**Files:**
- Modify: `settings.gradle.kts`, `build.gradle.kts`, `docker-compose.yml`
- Create: `mock-gateway/build.gradle.kts`, `mock-gateway/Dockerfile`, `mock-gateway/src/main/resources/application.yml`
- Create: `mock-gateway/src/main/java/com/mockpg/{MockGatewayApplication, AuthorizationController, AuthorizationStore, AdminController}.java`
- Test: `mock-gateway/src/test/java/com/mockpg/AuthorizationControllerTest.java`

**Interfaces:**
- Produces (HTTP, 앱의 Task 4와 테스트 지원 코드가 사용):
  - `POST /v1/authorizations` 요청 `{"requestId":String,"amount":long,"authToken":String}` → 200 `{"requestId","status":"APPROVED"|"DECLINED","extTxId":String|null,"declineCode":String|null}`
  - `GET /admin/stats` → 200 `{"authorizeCalls":long,"approvedCount":long}`
  - `POST /admin/reset` → 204
  - 컨테이너 내부 포트 `8090`, 환경변수 `MOCKPG_PROVIDER_ID`(기본 `A`)
  - Gradle: `:mock-gateway:bootJar`가 `mock-gateway/build/libs/mock-gateway.jar`를 만든다

**동작 규칙 (명세 대체 값, 여기서 확정):**
- `authToken == "mock-decline"` → `DECLINED`, `declineCode = "CARD_DECLINED"`
- `authToken`이 `mock-delay-<ms>` 형식 → 먼저 `APPROVED` 결과를 저장한 뒤 `<ms>`만큼 멈췄다가 응답한다 (승인 후 응답 지연·유실 재현)
- 그 밖의 토큰 → `APPROVED`, `extTxId = "<providerId>-" + UUID.randomUUID()`. 결과 캐시는 재시작·reset 시 사라진다. Phase 2에서 영속화한다
- 같은 `requestId`·같은 `amount` 재요청 → 저장된 결과를 그대로 반환하고 새 승인을 만들지 않는다(멱등). 동시 요청에도 승인은 1건이다(`ConcurrentHashMap.computeIfAbsent`).
- 같은 `requestId`에 다른 `amount` → 409 `{"code":"REQUEST_ID_CONFLICT"}`
- `amount <= 0` 또는 `requestId` 공백 → 400
- `authorizeCalls`는 받은 요청 수(재요청 포함), `approvedCount`는 승인된 서로 다른 `requestId` 수

- [ ] **Step 1: 서브프로젝트 빌드 구성**

`settings.gradle.kts`에 `include("mock-gateway")`. `mock-gateway/build.gradle.kts`: 플러그인 `java`, `org.springframework.boot` `4.2.0`, Java 21 toolchain, 의존성 `spring-boot-starter-webmvc`, 테스트 `spring-boot-starter-test`, `spring-boot-starter-webmvc-test`, `junit-platform-launcher`(testRuntimeOnly). BOM은 루트와 같은 `platform(SpringBootPlugin.BOM_COORDINATES)` 방식. `tasks.bootJar { archiveFileName = "mock-gateway.jar" }`. `application.yml`: `server.port: 8090`, `mockpg.provider-id: ${MOCKPG_PROVIDER_ID:A}`.

- [ ] **Step 2: 실패하는 테스트 작성** (`@WebMvcTest` 또는 `@SpringBootTest`+MockMvc)

```java
@Test void approvesAndIssuesExtTxId()            // status=APPROVED, extTxId="A-<UUID>", declineCode=null
@Test void declinesMockDeclineToken()           // status=DECLINED, declineCode="CARD_DECLINED", extTxId=null
@Test void sameRequestIdReturnsSameResult()      // 두 번 호출 → 같은 extTxId, stats: authorizeCalls=2, approvedCount=1
@Test void sameRequestIdDifferentAmountIs409()   // 409, code="REQUEST_ID_CONFLICT"
@Test void rejectsNonPositiveAmount()            // amount=0 → 400
@Test void concurrentSameRequestIdApprovesOnce() // 20스레드 동시 → extTxId 1종류, approvedCount=1
@Test void delayTokenStoresApprovalBeforeResponding() // mock-delay-300 → 응답 300ms 이상 소요, APPROVED
@Test void resetClearsState()                    // reset 후 stats 0, 같은 requestId 재승인 시 새 extTxId
@Test void freshStoreIssuesDifferentTransactionId() // 새 저장소의 첫 승인 ID가 이전 저장소와 다름
@Test void requestMasksAuthToken()                // 요청 문자열에 원문 없음
```

- [ ] **Step 3: 테스트가 실패하는지 확인**

Run: `./gradlew :mock-gateway:test`
Expected: 컴파일 실패 또는 FAIL

- [ ] **Step 4: 구현** — 위 동작 규칙대로 `AuthorizationStore`(상태 보관·UUID 발급), `AuthorizationController`, `AdminController`, `MockGatewayApplication`.

- [ ] **Step 5: 테스트 통과 확인**

Run: `./gradlew :mock-gateway:test`
Expected: 10 tests PASS

- [ ] **Step 6: 컨테이너 이미지와 compose 서비스**

`mock-gateway/Dockerfile`:
```dockerfile
FROM eclipse-temurin:21-jre
COPY build/libs/mock-gateway.jar /app.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app.jar"]
```
`docker-compose.yml`에 서비스 `mock-gateway-a` 추가: `build: ./mock-gateway`, 포트 `8091:8090`, `MOCKPG_PROVIDER_ID: A`. 루트 `build.gradle.kts`에 `tasks.test { dependsOn(":mock-gateway:bootJar"); systemProperty("mockpg.dir", project(":mock-gateway").projectDir.absolutePath) }`.

Run: `./gradlew :mock-gateway:bootJar && docker compose config -q && docker compose build mock-gateway-a`
Expected: 오류 없이 이미지 빌드 성공

- [ ] **Step 7: 전체 빌드 확인 후 커밋**

Run: `./gradlew build` → BUILD SUCCESSFUL
```bash
git add settings.gradle.kts build.gradle.kts docker-compose.yml mock-gateway
git commit -m "Mock Gateway 서브프로젝트: 멱등 승인 API와 관리용 통계 API"
```

---

### Task 2: 금액 값 타입과 결제 도메인 모델

DB 없이 단위 테스트로 `Money`의 규칙, 상태 전이, 금액 불변식 I-01을 고정한다. 엔티티에는 JPA 애너테이션을 달지만 이 Task의 테스트는 DB를 쓰지 않는다. 컬럼 매핑 검증은 Task 3에서 한다. 테이블·컬럼 이름은 Task 3의 스키마 표를 따른다.

**Files:**
- Create: `src/main/java/com/paymentlab/shared/money/{Money, MoneyConverter}.java`
- Create: `src/main/resources/db/migration/V2__payment_core.sql` (스키마는 Task 3의 표. 엔티티가 생기는 순간 스모크 테스트의 `ddl-auto: validate`가 테이블을 요구하므로 엔티티와 같은 Task에서 만든다)
- Create: `src/main/java/com/paymentlab/shared/Channel.java`
- Create: `src/main/java/com/paymentlab/payment/domain/*.java` (파일 구조 참조)
- Create: `src/main/java/com/paymentlab/order/OrderStub.java`
- Test: `src/test/java/com/paymentlab/shared/money/MoneyTest.java`, `src/test/java/com/paymentlab/payment/domain/{PaymentTest, PaymentAttemptTest}.java`, `src/test/java/com/paymentlab/order/OrderStubTest.java`

**Interfaces:**
- Produces:
  - `record Money(@JsonValue long value) implements Comparable<Money>` — compact 생성자에서 `value < 0`이면 `IllegalArgumentException`. 정적 `Money ZERO`, `static Money won(long value)`(`@JsonCreator`), `Money plus(Money other)`(`Math.addExact`, 넘치면 `ArithmeticException`), `Money minus(Money other)`(결과가 음수면 `IllegalArgumentException`), `boolean isPositive()`, `boolean isGreaterThan(Money other)`, `static Money sum(Collection<Money> amounts)`. record의 `equals`가 값 비교이므로 `BigDecimal`의 scale 문제가 없다. Jackson 애너테이션은 `com.fasterxml.jackson.annotation` 패키지(Jackson 3에서도 같은 패키지)
  - `@Converter(autoApply = true) class MoneyConverter implements AttributeConverter<Money, Long>` — null은 null로 변환
  - `enum Channel { ONLINE, POS }`
  - `enum PaymentMethod { CARD, POINT }`
  - `enum PaymentStatus { PROCESSING, UNKNOWN, PAID, FAILED; boolean isFinal() }` — `PAID`, `FAILED`만 최종
  - `enum LegStatus { PROCESSING, UNKNOWN, APPROVED, FAILED }`
  - `enum AttemptStatus { SENDING, UNKNOWN, SUCCEEDED, REJECTED }`
  - `record LegSpec(PaymentMethod method, Money amount)`
  - `enum PaymentErrorCode { IDEMPOTENCY_KEY_REQUIRED, INVALID_REQUEST, UNSUPPORTED_PAYMENT_METHOD, ORDER_NOT_FOUND, AMOUNT_MISMATCH, IDEMPOTENCY_KEY_REUSED, ORDER_ALREADY_HAS_ACTIVE_PAYMENT, PAYMENT_NOT_FOUND }`
  - `class PaymentException extends RuntimeException { PaymentException(PaymentErrorCode code, String message); PaymentErrorCode code() }`
  - `Payment.start(String orderRef, Channel channel, long memberId, Money amount, List<LegSpec> legs, Instant now) : Payment` — I-01 검사 후 `PROCESSING`, `currency="KRW"`. 메서드: `markPaid(PaymentLeg, PaymentAttempt, PaymentEntry, Instant)`, `markFailed(Instant)`, `markUnknown(Instant)`, getter `id()`, `status()`, `amount() : Money`, `updatedAt()` 등
  - `PaymentLeg.start(long paymentId, PaymentMethod method, Money amount) : PaymentLeg` — `PROCESSING`, `amount.isPositive()` 아니면 `IllegalArgumentException`. 메서드: `assignActiveAttempt(long attemptId)`(PROCESSING이고 활성 시도가 아직 없을 때만 허용, 아니면 `IllegalStateException`. Phase 2 재시도 때 조건을 다시 정의), `approve()`, `fail()`, `markUnknown()`
  - `PaymentAttempt.authorizeSending(long legId, String provider, String merchantRequestId, Money amount, Instant now) : PaymentAttempt` — `operation="AUTHORIZE"`, `attemptNo=1`, `SENDING`, `amount.isPositive()` 아니면 `IllegalArgumentException`. 메서드: `markSucceeded(String extTxId)`(extTxId가 null·공백·65자 이상이면 상태를 바꾸지 않고 `IllegalArgumentException`), `markRejected()`, `markUnknown(Instant nextCheckAt)`(null이면 상태를 바꾸지 않고 `NullPointerException`), `sourceRef() : String`(SUCCEEDED일 때만 `provider + ":" + extTxId`, 아니면 `IllegalStateException`). 검증 실패 시 status·lease·nextCheckAt은 호출 전 그대로다
  - `PaymentEntry.authorized(PaymentAttempt attempt, Instant now) : PaymentEntry` — `action="AUTHORIZE"`. ID가 있고 SUCCEEDED인 시도만 받는다(아니면 `IllegalStateException`). legId·attemptId·amount는 시도에서, `sourceRef`는 `attempt.sourceRef()`에서 가져온다. 호출자는 sourceRef를 지정할 수 없다(I-05의 `U(source_ref)` 방어가 "같은 외부 거래 = 같은 문자열"을 전제로 하기 때문). `"AUTHORIZE"` 문자열 상수는 Attempt와 Entry가 하나를 공유한다
  - `OrderStub`: getter `id()`, `orderRef()`, `channel()`, `memberId()`, `amount() : Money`, `activePaymentId()`(nullable `Long`), `assignActivePayment(long paymentId)`, 생성 팩토리 `OrderStub.of(String orderRef, Channel channel, long memberId, Money amount, Instant now)`(`amount.isPositive()` 아니면 `IllegalArgumentException`)

**전이 규칙 (PDF p.7):**
- I-02는 단일 CARD 기준으로 `markPaid`에서 검사한다. Leg가 해당 Payment 소속이고 APPROVED이며, 그 Leg의 활성 Attempt가 SUCCEEDED여야 한다. AUTHORIZE Entry의 legId·attemptId가 일치하고 `entry.sourceRef().equals(attempt.sourceRef())`이며 Payment·Leg·Attempt·Entry 금액이 모두 같아야 한다. 위반 시 예외로 TX2 전체를 롤백한다.
- `Payment.start`의 I-01 검사 중 합산 오버플로(`ArithmeticException`)나 null 금액·null Leg도 `PaymentException(AMOUNT_MISMATCH)`로 바꾼다.
- SENDING 생성 시 `leaseUntil = now + 10s`(프로젝트 선택값), `nextCheckAt = null`. SENDING 이탈 시 lease를 비우고 UNKNOWN에서만 다음 조회 시각을 둔다. Phase 2에서 만료된 SENDING은 원 결제사에 조회한다.
- Attempt: `SENDING → SUCCEEDED | REJECTED | UNKNOWN`, `UNKNOWN → SUCCEEDED | REJECTED`. 그 밖의 전이(예: `UNKNOWN → SENDING`, `SUCCEEDED → REJECTED`)는 `IllegalStateException`.
- Payment: `PROCESSING → PAID | FAILED | UNKNOWN`, `UNKNOWN → PAID | FAILED`. 그 밖은 `IllegalStateException`. `updatedAt` 갱신.
- `Payment.start` 검사(I-01): legs가 비어 있지 않음, 각 Leg 금액 `isPositive()`, `Money.sum(Leg 금액).equals(amount)`, `amount.isPositive()`. 위반 시 `PaymentException(AMOUNT_MISMATCH)`.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// MoneyTest
@Test void rejectsNegativeValue()                        // Money.won(-1) → IllegalArgumentException
@Test void plusAndSum()                                  // won(20000).plus(won(80000)) == won(100000), sum([20000, 80000]) == won(100000), sum([]) == ZERO
@Test void minusBelowZeroIsRejected()                    // won(100).minus(won(101)) → IllegalArgumentException
@Test void plusOverflowIsRejected()                      // won(Long.MAX_VALUE).plus(won(1)) → ArithmeticException
@Test void equalityIsByValue()                           // won(80000).equals(won(80000)), compareTo == 0
@Test void serializesAsPlainNumber()                     // JsonMapper로 직렬화 → "80000", 역직렬화 "80000" → won(80000)
@Test void converterMapsToLongAndBack()                  // MoneyConverter: won(5) ↔ 5L, null ↔ null
// PaymentTest
@Test void startsProcessingWhenLegSumEqualsAmount()      // amount=80000, legs=[CARD 80000] → PROCESSING, currency "KRW"
@Test void rejectsLegSumMismatch()                       // amount=80000, legs=[CARD 70000] → PaymentException code AMOUNT_MISMATCH
@Test void rejectsNonPositiveLegAmount()                 // legs=[CARD 0] → AMOUNT_MISMATCH
@Test void unknownCanBecomePaid()                        // markUnknown → markPaid → PAID
@Test void paidCannotBecomeFailed()                      // markPaid → markFailed → IllegalStateException
@Test void finalStatusesArePaidAndFailedOnly()           // isFinal: PAID,FAILED true / PROCESSING,UNKNOWN false
@Test void rejectsInvalidApprovalEvidence() // 소속·활성 시도·승인 상태·금액 불일치 각각 PAID 불가
@Test void rejectsMismatchedSourceRef()     // 다른 시도에서 만든 Entry(sourceRef 불일치) → PAID 불가, PROCESSING 유지
@Test void legSumOverflowIsAmountMismatch() // Leg 금액 Long.MAX_VALUE 두 개 → AMOUNT_MISMATCH
// PaymentAttemptTest
@Test void leaseExistsOnlyWhileSending() // 생성 시 10초, 결과 반영 후 null
@Test void rejectsMissingExtTxId()       // markSucceeded(null) → 예외, SENDING·lease 유지
@Test void rejectsBlankExtTxId()         // "  " → 예외, 상태 유지
@Test void rejectsTooLongExtTxId()       // 65자 → 예외, 상태 유지 (64자는 허용)
@Test void unknownRequiresNextCheckAt()  // markUnknown(null) → 예외, SENDING·lease 유지
@Test void unknownCanBecomeRejected()
@Test void rejectsZeroAmount()           // authorizeSending 0원 → 예외
@Test void sendingToUnknownToSucceeded()                 // ext_tx_id 기록 확인
@Test void unknownCannotGoBackToSending()                // PDF p.7 "SENDING을 CREATED로 되돌리지 않는다"의 Phase 1 대응
@Test void succeededCannotBeRejected()
// OrderStubTest
@Test void assignsActivePayment()
@Test void rejectsZeroOrderAmount()       // OrderStub.of 0원 → 예외
// PaymentLegTest (신규)
@Test void approvedCannotBecomeFailed()
@Test void failedCannotBecomeApproved()
@Test void cannotReplaceActiveAttempt()  // 두 번째 assignActiveAttempt → 예외, 첫 ID 유지
@Test void rejectsZeroAmount()
// PaymentEntryTest (신규)
@Test void derivesSourceRefFromSuccessfulAttempt() // provider "MOCKPG", extTxId "tx-1" → sourceRef "MOCKPG:tx-1", legId·attemptId·amount도 시도와 같음
@Test void rejectsUnsuccessfulAttempt()  // SENDING 시도 → 예외
@Test void rejectsUnsavedAttempt()       // id 없는 SUCCEEDED 시도 → 예외
// 잘못된 전이를 거부하는 테스트는 예외와 함께 기존 상태가 유지되는지도 단언한다
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests 'com.paymentlab.shared.money.*' --tests 'com.paymentlab.payment.domain.*' --tests 'com.paymentlab.order.*'` → 컴파일 실패

- [ ] **Step 3: 구현** — `Money`와 `MoneyConverter`를 먼저 만들고, 엔티티는 JPA로 작성(`@Entity`, 테이블/컬럼 이름은 Task 3 스키마와 동일, `@Enumerated(STRING)`, `@Version long version`, 금액 필드는 `Money` 타입이며 컨버터가 자동 적용). JPA용 `protected` 기본 생성자, 상태 변경은 위 도메인 메서드로만. 사용하지 않는 setter는 만들지 않는다.

- [ ] **Step 4: 통과 확인** — 같은 명령, 35 tests PASS. 이어서 `./gradlew test` 전체 PASS (스모크 테스트의 `ddl-auto: validate`가 엔티티와 V2 스키마의 일치를 검증한다)

- [ ] **Step 5: 커밋** — `git commit -m "금액 값 타입 Money와 결제 도메인 모델: 상태 전이와 금액 불변식 I-01"`

---

### Task 3: 스키마, 리포지토리, 통합 테스트 기반

[Task 3 코드 리뷰 및 후속 검증 체크리스트](../reviews/2026-12-15-phase1-task3-review.md) · 검토 커밋 `3a3884b`

**Files:**
- Create: `src/main/java/com/paymentlab/order/OrderStubRepository.java`, `payment/infrastructure/*Repository.java`, `shared/idempotency/{IdempotencyRequest, IdempotencyRequestRepository}.java`
- Create: `src/test/java/com/paymentlab/support/{IntegrationTest, MockGatewayClient, TestOrders}.java`
- Test: `src/test/java/com/paymentlab/payment/infrastructure/SchemaConstraintTest.java`

**Interfaces:**
- Produces:
  - `OrderStubRepository extends JpaRepository<OrderStub, Long>`: `@Lock(PESSIMISTIC_WRITE) Optional<OrderStub> findForUpdate(Channel channel, String orderRef)` (JPQL)
  - `PaymentRepository`: `@Lock(PESSIMISTIC_WRITE) Optional<Payment> findForUpdateById(long id)`
  - `PaymentLegRepository`: `List<PaymentLeg> findByPaymentIdOrderByIdAsc(long paymentId)`, `@Lock(PESSIMISTIC_WRITE) Optional<PaymentLeg> findForUpdateById(long id)`
  - `PaymentAttemptRepository`: `@Lock(PESSIMISTIC_WRITE) Optional<PaymentAttempt> findForUpdateById(long id)`
  - `PaymentEntryRepository`: `long countByLegId(long legId)`
  - `IdempotencyRequest.of(String clientScope, String operation, String idemKey, String payloadHash, long paymentId, Instant now)`, getter `payloadHash()`, `paymentId()`
  - `IdempotencyRequestRepository`: `Optional<IdempotencyRequest> findByClientScopeAndOperationAndIdemKey(String, String, String)`
  - 테스트 지원: `abstract class IntegrationTest` (`@SpringBootTest`), `MockGatewayClient`(`stats() : Stats(long authorizeCalls, long approvedCount)`, `reset()`), `TestOrders.create(String orderRef, Channel channel, long amount) : OrderStub`(memberId 1, 테스트 편의를 위해 `long`을 받아 `Money.won`으로 감싼다)

**스키마 (PDF p.5, 여기서 확정. `V2__payment_core.sql`은 Task 2에서 이 표대로 만든다):**

| 테이블 | 컬럼 | 제약/인덱스 |
|---|---|---|
| `orders` | id PK AI, order_ref VARCHAR(64), channel VARCHAR(16), member_id BIGINT, amount BIGINT, active_payment_id BIGINT NULL, created_at DATETIME(6) | U(channel, order_ref) |
| `payment` | id, order_ref, channel, member_id, amount BIGINT, currency CHAR(3), status VARCHAR(16), version BIGINT, created_at, updated_at DATETIME(6) | idx(channel, order_ref), idx(status, updated_at) |
| `payment_leg` | id, payment_id FK, method VARCHAR(16), amount, status, active_attempt_id BIGINT NULL, version | U(payment_id, method) |
| `payment_attempt` | id, leg_id FK, operation VARCHAR(16), attempt_no INT, provider VARCHAR(16), merchant_request_id VARCHAR(64), ext_tx_id VARCHAR(64) NULL, amount, status, lease_until DATETIME(6) NULL, next_check_at DATETIME(6) NULL, version, created_at, updated_at | U(leg_id, operation, attempt_no), U(provider, merchant_request_id), idx(status, next_check_at) |
| `payment_entry` | id, leg_id FK, attempt_id BIGINT NULL, action VARCHAR(16), amount, source_ref VARCHAR(128), created_at | U(source_ref), idx(leg_id, created_at) |
| `idempotency_request` | id, client_scope VARCHAR(32), operation VARCHAR(32), idem_key VARCHAR(100), payload_hash CHAR(64), payment_id BIGINT, created_at | U(client_scope, operation, idem_key) |

`order_ref`(두 테이블), `idem_key`, `merchant_request_id`, `ext_tx_id`, `source_ref`에는 `CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin`을 명시한다. 멱등성 복합 UNIQUE 제약 이름은 `uk_idempotency_scope_operation_key`로 고정한다. 복합 키 구성 컬럼과 source_ref는 NOT NULL이다.

금액 컬럼에는 `CHECK (amount > 0)`을 건다. `payment_attempt`에는 `CHECK (status <> 'UNKNOWN' OR next_check_at IS NOT NULL)`을 건다(다음 조회 시각 없는 UNKNOWN이 복구 조회에서 영구히 빠지는 것을 DB에서도 막는다). `payment_entry.attempt_id`는 `payment_attempt.id`를 가리키는 nullable FK다. `recovery_task`는 Phase 2에서 만든다.

**IntegrationTest 규칙:** MySQL(`mysql:9.7`, `@ServiceConnection`)과 Mock Gateway 컨테이너를 static 싱글턴으로 한 번만 띄워 모든 통합 테스트가 공유한다. Mock Gateway 이미지는 `ImageFromDockerfile`로 시스템 속성 `mockpg.dir`의 `Dockerfile`과 `build/libs/mock-gateway.jar`에서 만들고, `@DynamicPropertySource`로 `payment.gateway.providers.A.base-url`을 주입한다. `@BeforeEach`에서 6개 테이블을 비우고(외래키 순서 또는 `SET FOREIGN_KEY_CHECKS=0`) `MockGatewayClient.reset()`을 호출한다.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
class SchemaConstraintTest extends IntegrationTest {
  @Test void unknownAttemptRequiresNextCheckAt()   // status='UNKNOWN', next_check_at NULL 행을 네이티브 SQL로 넣으면 CHECK 위반
  @Test void duplicateSourceRefIsRejected()          // 같은 source_ref Entry 2건 저장 → DataIntegrityViolationException (I-05의 최종 방어)
  @Test void duplicateIdempotencyKeyIsRejected()     // 같은 (scope, operation, key) 2건 → DataIntegrityViolationException
  @Test void identifiersAreCaseSensitive() // 동일 scope에서 ABC와 abc 키 각각 저장·조회, 주문·외부 ID·원장 참조도 검증
  @Test void duplicateOrderRefPerChannelIsRejected() // 같은 (channel, order_ref) 주문 2건 → 예외
  @Test void findForUpdateLocksOrderRow()            // 트랜잭션 A가 findForUpdate로 잠근 동안 B의 findForUpdate가 A 커밋 전까지 반환하지 않음 (CountDownLatch와 타임스탬프로 검증)
}
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*SchemaConstraintTest'` → FAIL(테이블 없음 또는 컴파일 실패)

- [ ] **Step 3: 구현** — 리포지토리, 테스트 지원 클래스. (`V2__payment_core.sql`은 Task 2에서 이미 만들었다. 제약 누락이 발견되면 `V3`를 추가하지 말고 아직 공유되지 않은 V2를 고친다.) 기존 스모크 테스트(`PaymentLabApplicationTests`)는 그대로 둔다.

- [ ] **Step 4: 통과 확인** — Run: `./gradlew test` → 전체 PASS (스모크 테스트가 Task 2 엔티티와 V2 스키마의 일치를 계속 검증한다)

- [ ] **Step 5: 커밋** — `git commit -m "결제 코어 스키마(V2)와 리포지토리, 통합 테스트 기반"`

---

### Task 4: 결제사 포트와 HTTP 어댑터

[Task 4 코드 리뷰 및 응답 오류 재현 사례](../reviews/2026-12-15-phase1-task4-review.md) · 검토 커밋 `4b1fbfd`

**Files:**
- Create: `src/main/java/com/paymentlab/gateway/port/{PaymentGateway, AuthorizationRequest, GatewayResult}.java`
- Create: `src/main/java/com/paymentlab/gateway/adapter/{HttpPaymentGateway, GatewayProperties, GatewayConfig}.java`
- Modify: `src/main/resources/application.yml` (`payment.gateway` 설정, local 프로필 `base-url: http://localhost:8091`)
- Test: `src/test/java/com/paymentlab/gateway/adapter/HttpPaymentGatewayTest.java`, `src/test/java/com/paymentlab/gateway/port/AuthorizationRequestTest.java`

**Interfaces:**
- Consumes: Task 1의 `POST /v1/authorizations` 계약
- Produces:
  - `interface PaymentGateway { GatewayResult authorize(AuthorizationRequest request); }` — 예상 가능한 통신·응답 오류는 Unknown으로 반환한다
  - `record AuthorizationRequest(String provider, String merchantRequestId, Money amount, String authToken)` — `toString()`은 `authToken`을 `****`로 가린다. 어댑터가 HTTP 본문을 만들 때 `amount.value()`를 쓴다
  - `sealed interface GatewayResult` + `record Approved(String extTxId)`, `record Declined(String declineCode)`, `record Unknown(String reason)`
  - `@ConfigurationProperties("payment.gateway") record GatewayProperties(String defaultProvider, Map<String, Provider> providers)`, `record Provider(URI baseUrl, Duration connectTimeout, Duration readTimeout)` — 기본값 `defaultProvider=A`, connect `300ms`, read `2s`
  - `HttpPaymentGateway(Map<String, RestClient> clientsByProvider)` — `GatewayConfig`가 Provider별로 JDK `HttpClient`(connect timeout) + `JdkClientHttpRequestFactory`(read timeout)로 `RestClient`를 만든다

- [ ] **Step 1: 실패하는 테스트 작성** (`MockRestServiceServer.bindTo(RestClient.Builder)`로 응답을 흉내낸다)

```java
@Test void approvedBodyBecomesApproved()      // 200 {"requestId":"r-1","status":"APPROVED","extTxId":"A-000001"} → Approved("A-000001")
@Test void declinedBodyBecomesDeclined()      // 200 {"requestId":"r-1","status":"DECLINED","declineCode":"CARD_DECLINED"} → Declined("CARD_DECLINED")
@Test void invalidResponseIsUnknown() // 빈 본문, 요청 ID 누락·불일치, extTxId 누락·공백·65자, declineCode 누락·공백, 3xx 각각 검증
@Test void serverErrorIsUnknown()             // 500 → Unknown
@Test void clientErrorIsUnknown()             // 400, 409 → Unknown (4xx만으로 실패 확정 금지)
@Test void unparseableBodyIsUnknown()         // 200 "not-json" 및 200 {"requestId":"r-1","status":"WEIRD"} → Unknown
@Test void connectionRefusedIsUnknown()       // 실제 RestClient로 닫힌 포트(예: 빈 ServerSocket을 열었다 닫은 포트) 호출 → Unknown
@Test void sendsRequestIdAmountAndToken()     // 요청 본문 JSON에 requestId, amount, authToken이 들어감
// AuthorizationRequestTest
@Test void toStringMasksAuthToken()           // toString()에 "mock-token-1"이 없고 "****"가 있음
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests 'com.paymentlab.gateway.*'` → 컴파일 실패

- [ ] **Step 3: 구현** — `HttpPaymentGateway.authorize`는 HTTP 200이고 응답 requestId가 merchantRequestId와 정확히 일치할 때만 상태를 판정한다. APPROVED는 공백이 아닌 1~64자 extTxId, DECLINED는 공백이 아닌 declineCode가 필수다. 계약 위반·통신 오류·역직렬화 오류는 사유별 Unknown으로 반환한다. 예상하지 못한 내부 예외는 별도로 기록하고 전파해 TX1의 SENDING을 유지한다. 로그에는 요청 ID, 결과 분류, 예외 타입만 남긴다.

- [ ] **Step 4: 통과 확인** — 같은 명령, 9 tests PASS

- [ ] **Step 5: 커밋** — `git commit -m "결제사 포트와 HTTP 어댑터: 명시적 응답 외에는 UNKNOWN으로 분류"`

---

### Task 5: 결제 애플리케이션 서비스

PDF p.8의 구조를 그대로 따른다. `PaymentService`는 트랜잭션이 없고, `PaymentPreparation`(TX1)과 `PaymentCompletion`(TX2)은 별도 빈이다(자기 호출로 트랜잭션이 합쳐지는 것을 막기 위해).

**Files:**
- Create: `src/main/java/com/paymentlab/shared/idempotency/PayloadHasher.java`
- Create: `src/main/java/com/paymentlab/payment/application/*.java` (파일 구조 참조)
- Test: `src/test/java/com/paymentlab/shared/idempotency/PayloadHasherTest.java`, `src/test/java/com/paymentlab/payment/application/PaymentServiceIntegrationTest.java`

**Interfaces:**
- Consumes: Task 2 도메인 메서드, Task 3 리포지토리·`IntegrationTest`·`TestOrders`·`MockGatewayClient`, Task 4 `PaymentGateway`·`GatewayProperties.defaultProvider()`
- Produces:
  - `record PayCommand(String idempotencyKey, String orderRef, Channel channel, List<LegSpec> legs, String authToken)` — `toString()`에서 `authToken` 가림
  - `PayloadHasher.hash(String orderRef, Channel channel, List<LegSpec> legs) : String` — SHA-256 소문자 hex. 정규화 문자열은 `orderRef + "|" + channel + "|" + legs를 method 이름순 정렬해 "METHOD:" + amount.value()를 ","로 이은 것` (예: `O-1001|ONLINE|CARD:80000`). `authToken`은 넣지 않는다
  - `record PreparedPayment(long paymentId, boolean ownedByCaller, Long attemptId, AuthorizationRequest request)` — `ownedByCaller=false`면 `attemptId`, `request`는 null
  - `PaymentPreparation.prepareAndClaim(PayCommand) : PreparedPayment` — `@Transactional(isolation = READ_COMMITTED)`
  - `PaymentPreparation.findExisting(PayCommand) : PreparedPayment` — `@Transactional(readOnly = true, isolation = READ_COMMITTED)`, 멱등 키 충돌 후 새 트랜잭션에서 조회용
  - `PaymentCompletion.applyResult(long attemptId, GatewayResult result) : void` — `@Transactional(isolation = READ_COMMITTED)`
  - `PaymentService.pay(PayCommand) : PayOutcome`, `record PayOutcome(PaymentView view, boolean created)`
  - `PaymentQuery.view(long paymentId) : PaymentView` — PaymentRepository의 단일 JOIN 프로젝션으로 Payment와 Leg를 함께 읽는다. 없으면 `PaymentException(PAYMENT_NOT_FOUND)`
  - `record PaymentView(long paymentId, PaymentStatus status, Money amount, List<LegView> legs, Instant updatedAt)`, `record LegView(PaymentMethod method, Money amount, LegStatus status)`

**`prepareAndClaim` 순서 (이 순서가 동시성 보장의 근거다):**
1. `OrderStubRepository.findForUpdate(channel, orderRef)`로 주문 행을 잠근다. 없으면 `ORDER_NOT_FOUND`.
2. 멱등 행을 `(clientScope = channel.name(), operation = "CREATE_PAYMENT", idemKey)`로 찾는다. 있으면 해시가 같을 때 `PreparedPayment(paymentId, false, null, null)`을 반환하고, 다르면 `IDEMPOTENCY_KEY_REUSED`.
3. Phase 1 수단 검사: `legs.size() != 1 || legs.getFirst().method() != CARD`이면 `UNSUPPORTED_PAYMENT_METHOD`. Leg 합계 ≠ `order.amount()`이면 `AMOUNT_MISMATCH`.
4. `order.activePaymentId()`가 있고 그 결제 상태가 `FAILED`가 아니면 `ORDER_ALREADY_HAS_ACTIVE_PAYMENT`.
5. `Payment.start` → `PaymentLeg.start` → `PaymentAttempt.authorizeSending(provider = defaultProvider, merchantRequestId = UUID 문자열)` 저장 → `leg.assignActiveAttempt` → `order.assignActivePayment` → `IdempotencyRequest` 저장 후 `flush`. 커밋 시점에 Attempt는 이미 `SENDING`이다(PDF p.9 "TX 커밋 후 호출 전 종료 → SENDING").

**`PaymentService.pay` 흐름:** `prepareAndClaim` 호출 → TX1 롤백 후 중복 키 오류의 제약 이름이 `uk_idempotency_scope_operation_key`일 때만 새 트랜잭션의 `findExisting`으로 재조회(동일 범위·키에서 해시가 다르면 409, 같으면 기존 결제 반환, 행이 없거나 제약을 식별할 수 없으면 원래 예외 전파). 다른 무결성 예외는 그대로 전파 → `ownedByCaller=false`면 `PayOutcome(query.view(id), false)` → 아니면 `gateway.authorize(request)` → `completion.applyResult(attemptId, result)` → `PayOutcome(query.view(id), true)`.

**`applyResult` 규칙:** Payment → Leg → Attempt 순서로 `findForUpdateById` 잠금(PDF p.8 락 순서). Attempt ID로 상위 ID만 먼저 조회한 후 잠근 행에서 소속 관계를 다시 확인한다. Attempt가 `SENDING`이 아니면 아무것도 하지 않는다(중복 반영 방지). SENDING일 때 Payment·Leg가 PROCESSING이고 `leg.activeAttemptId == attempt.id`인지 검증한다. 불일치 시 관련 ID와 사유를 운영 로그에 남기고 롤백한다. `Approved` → Attempt `SUCCEEDED`, Entry 1건(`PaymentEntry.authorized(attempt, now)`, sourceRef는 도메인이 `provider + ":" + extTxId`로 만든다), Leg `APPROVED`, Task 2의 I-02 검사 후 Payment `PAID`. `Declined` → `REJECTED`, `FAILED`, `FAILED`. `Unknown` → Attempt `UNKNOWN`(`nextCheckAt = now + 5s`, PDF p.9 첫 조회 간격), Leg `UNKNOWN`, Payment `UNKNOWN`.

- [ ] **Step 1: 실패하는 테스트 작성**

```java
// PayloadHasherTest
@Test void hashIsStableAndIgnoresLegOrder()       // 같은 입력 → 같은 64자 hex
@Test void hashDiffersWhenAmountDiffers()

// PaymentServiceIntegrationTest extends IntegrationTest  (주문은 TestOrders.create("O-1001", ONLINE, 80000))
@Test void tokenOnlyChangeReplaysPayment() // 토큰만 변경 시 같은 ID, 호출 1회
@Test void duplicateCompletionIsIgnored() // 결과 두 번 반영, Entry 1건
@Test void inactiveAttemptCannotComplete() // 상태 유지, 원장 0건
@Test void failedEntryInsertRollsBackCompletion() // source_ref 충돌 유도 후 새 TX에서 PROCESSING·SENDING 유지, 새 Entry 없음
@Test void unrelatedConstraintFailurePropagates() // 다른 제약 위반 시 findExisting 호출 없음
@Test void approvedCardPaymentBecomesPaid()
    // created=true, PAID, Leg APPROVED, entry 1건, source_ref가 "A:A-"로 시작, mock stats authorizeCalls=1
@Test void declinedCardPaymentBecomesFailed()     // authToken "mock-decline" → FAILED, entry 0건
@Test void unknownWhenGatewayResponseTimesOut()
    // authToken "mock-delay-3000"(read 2s 초과) → UNKNOWN, Attempt UNKNOWN·next_check_at not null, entry 0건,
    // mock stats approvedCount=1 (결제사는 승인했지만 우리는 미확정으로 남긴다)
@Test void sameKeySamePayloadReturnsExistingPayment() // 두 번째 pay → created=false, 같은 paymentId, authorizeCalls=1
@Test void sameKeyDifferentPayloadIsRejected()    // 금액만 다른 두 번째 → IDEMPOTENCY_KEY_REUSED
@Test void amountMismatchCreatesNothing()         // legs CARD 70000 → AMOUNT_MISMATCH, payment 0행, authorizeCalls=0
@Test void pointLegIsNotSupportedYet()            // legs POINT 80000 → UNSUPPORTED_PAYMENT_METHOD, authorizeCalls=0
@Test void unknownOrderIsRejected()               // ORDER_NOT_FOUND
@Test void newPaymentAllowedAfterFailedPayment()  // 1차 mock-decline(FAILED) → 다른 키로 2차 → PAID
@Test void newPaymentRejectedAfterPaid()          // 1차 PAID → 다른 키로 2차 → ORDER_ALREADY_HAS_ACTIVE_PAYMENT
@Test void newPaymentRejectedWhileUnknown()       // 1차 UNKNOWN → 다른 키로 2차 → ORDER_ALREADY_HAS_ACTIVE_PAYMENT (I-05: UNKNOWN은 신규 승인 근거가 아님)
@Test void gatewayIsCalledOutsideTransaction()
    // @MockitoSpyBean PaymentGateway에서 authorize 호출 시점의
    // TransactionSynchronizationManager.isActualTransactionActive() == false
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*PayloadHasherTest' --tests '*PaymentServiceIntegrationTest'` → 컴파일 실패

- [ ] **Step 3: 구현** — 위 순서와 규칙대로.

- [ ] **Step 4: 통과 확인** — 같은 명령, 19 tests PASS. 이어서 `./gradlew test` 전체 PASS.

- [ ] **Step 5: 커밋** — `git commit -m "결제 애플리케이션 서비스: TX1 준비, 트랜잭션 밖 승인 호출, TX2 결과 반영"`

---

### Task 6: 결제 API

**Files:**
- Modify: `build.gradle.kts` (testImplementation `spring-boot-starter-webmvc-test`)
- Create: `src/main/java/com/paymentlab/payment/api/{PaymentController, PaymentRequest, LegRequest, PaymentErrorHandler}.java`
- Test: `src/test/java/com/paymentlab/payment/api/PaymentApiTest.java`

**Interfaces:**
- Consumes: Task 5 `PaymentService.pay`, `PaymentQuery.view`, `PayOutcome`, `PaymentView`
- Produces (HTTP):
  - `POST /v1/payments` 헤더 `Idempotency-Key`(필수, 1~100자), 본문 `{"orderRef","channel","legs":[{"method","amount"}],"authToken"}` → 본문 `PaymentView` JSON (`paymentId`, `status`, `amount`, `legs[].method/amount/status`, `updatedAt`)
  - `GET /v1/payments/{id}` → 200 `PaymentView`, 없으면 404
  - 오류는 `ProblemDetail`(RFC 9457) + 확장 속성 `code`(= `PaymentErrorCode` 이름)

**응답 코드 매핑:**
- 성공: `created && status.isFinal()` → 201, `!status.isFinal()` → 202, `!created && status.isFinal()` → 200
- 오류: `IDEMPOTENCY_KEY_REQUIRED`·`INVALID_REQUEST`·`UNSUPPORTED_PAYMENT_METHOD` → 400, `ORDER_NOT_FOUND`·`PAYMENT_NOT_FOUND` → 404, `AMOUNT_MISMATCH` → 422, `IDEMPOTENCY_KEY_REUSED`·`ORDER_ALREADY_HAS_ACTIVE_PAYMENT` → 409
- Bean Validation 실패(`@NotBlank orderRef`, `@NotNull channel`, `@NotEmpty List<@NotNull @Valid LegRequest> legs`, `@NotBlank authToken`, `@NotNull method`, `@Positive amount`)와 잘못된 enum 값은 `INVALID_REQUEST` 400

- [ ] **Step 1: 실패하는 테스트 작성** (`@SpringBootTest` + `@AutoConfigureMockMvc`, `IntegrationTest` 상속)

```java
@Test void approvedPaymentReturns201()            // status 201, $.status="PAID", $.legs[0].status="APPROVED"
@Test void declinedPaymentReturns201WithFailed()  // mock-decline → 201, $.status="FAILED"
@Test void unknownPaymentReturns202()             // mock-delay-3000 → 202, $.status="UNKNOWN"
@Test void replayOfFinalPaymentReturns200()       // 같은 키·같은 본문 2회 → 두 번째 200, 같은 paymentId
@Test void replayOfUnknownPaymentReturns202()     // UNKNOWN 결제 재요청 → 202
@Test void reusedKeyWithDifferentBodyReturns409() // $.code="IDEMPOTENCY_KEY_REUSED"
@Test void missingIdempotencyKeyReturns400()      // $.code="IDEMPOTENCY_KEY_REQUIRED"
@Test void tooLongIdempotencyKeyReturns400()      // 101자 → $.code="INVALID_REQUEST"
@Test void masksTokenOnInvalidRequest() // PaymentRequest.toString, 오류 본문·캡처 로그에 토큰 원문 없음
@Test void invalidLegsCreateNothing() // null 요소, CARD+CARD, CARD+POINT, POINT+POINT, POINT 단독, 0원 → 400, 결제·호출 0건
@Test void invalidBodyReturns400()                // amount=-1, channel="WEB", legs=[] 각각 → $.code="INVALID_REQUEST"
@Test void amountMismatchReturns422()             // $.code="AMOUNT_MISMATCH"
@Test void getPaymentReturnsView()                // 200, 생성 응답과 같은 paymentId·status
@Test void getUnknownPaymentReturns404()          // $.code="PAYMENT_NOT_FOUND"
```

- [ ] **Step 2: 실패 확인** — Run: `./gradlew :test --tests '*PaymentApiTest'` → 컴파일 실패

- [ ] **Step 3: 구현** — `LegRequest(PaymentMethod method, long amount)`는 `@Positive long`으로 검증한 뒤 `Money.won(amount)`로 바꾼다. 응답의 `amount`는 `Money`의 `@JsonValue` 덕분에 숫자로 나간다(`approvedPaymentReturns201`에서 `$.amount == 80000`, `$.legs[0].amount == 80000`을 함께 단언). 컨트롤러는 요청을 `PayCommand`로 바꾸고 `PayOutcome`을 위 규칙대로 `ResponseEntity`로 바꾸는 일만 한다. `PaymentErrorHandler`는 `@RestControllerAdvice`.

- [ ] **Step 4: 통과 확인** — 같은 명령, 14 tests PASS

- [ ] **Step 5: 커밋** — `git commit -m "결제 생성·조회 API와 응답 코드 규칙"`

---

### Task 7: 동시성 인수 테스트 T01, T02

Phase 1 완료 조건(PDF p.19 "단일 결제 성공/거절, 중복 요청·주문 차단 T01–02")을 실제 HTTP 동시 요청으로 검증한다.

**Files:**
- Test: `src/test/java/com/paymentlab/acceptance/PaymentConcurrencyAcceptanceTest.java`

**Interfaces:**
- Consumes: Task 6 HTTP API, Task 3 `IntegrationTest`·`MockGatewayClient`·`TestOrders`

동시 요청은 `@SpringBootTest(webEnvironment = RANDOM_PORT)`에서 JDK `HttpClient`로 보낸다. 20개 스레드가 `CountDownLatch` 하나를 기다렸다가 동시에 출발하고, 각 요청은 30초 안에 끝나야 한다.

- [ ] **Step 1: 테스트 작성**

```java
@Test void t01_sameKeyConcurrent20Requests()
    // 같은 Idempotency-Key·같은 본문 20건 동시
    // → 모든 응답이 같은 paymentId, 201은 정확히 1건, 나머지는 200 또는 202, 4xx/5xx 0건
    // → DB payment 1행, payment_entry 1행, mock stats authorizeCalls=1, approvedCount=1
@Test void t01_sameKeyDifferentPayloadIs409()
    // 첫 결제 완료 후 같은 키·다른 금액 → 409 IDEMPOTENCY_KEY_REUSED
@Test void sameKeyDifferentOrdersRace()
    // 같은 채널, 다른 주문 두 개, 동일 키. 테스트용 spy로 두 TX의 최초 멱등 조회가 모두 빈 결과를 얻은 직후 배리어에서 합류
    // → 201 하나, 409 IDEMPOTENCY_KEY_REUSED 하나, 패자 주문 active_payment_id null, 결제·원장·승인 각 1건
@Test void replayAndConflictDuringAuthorization()
    // gateway spy로 TX1 커밋 뒤 호출을 일시 정지. 같은 키 → 동일 ID PROCESSING 202, 다른 키 → 409
    // finally에서 정지 해제 후 최초 요청 201, 승인 1회. 모든 배리어에 제한 시간 적용
@Test void t02_sameOrderDifferentKeysConcurrent20Requests()
    // 같은 orderRef, 서로 다른 키 20건 동시
    // → 201 정확히 1건, 409(ORDER_ALREADY_HAS_ACTIVE_PAYMENT) 19건
    // → DB payment 1행, mock stats authorizeCalls=1, approvedCount=1
```

- [ ] **Step 2: 실행** — Run: `./gradlew :test --tests '*PaymentConcurrencyAcceptanceTest'`
Expected: 5 tests PASS. 앞 Task들이 순서대로 구현됐다면 처음부터 통과해야 한다. 실패하면 테스트를 고치지 말고 원인(락 순서, 격리 수준, 멱등 행 flush 시점)을 찾아 앱 코드를 고친다. 5번 연속 실행해서 매번 통과하는지도 확인한다: `for i in 1 2 3 4 5; do ./gradlew :test --tests '*PaymentConcurrencyAcceptanceTest' --rerun-tasks -q || break; done`

- [ ] **Step 3: 전체 빌드** — Run: `./gradlew clean build` → BUILD SUCCESSFUL

- [ ] **Step 4: 로컬 실행 확인** — `docker compose up -d --build` 후 `./gradlew bootRun --args='--spring.profiles.active=local'`을 띄우고, MySQL에 `orders` 행 하나를 넣은 뒤 `curl`로 `POST /v1/payments`를 보내 201과 `PAID`를 확인한다. 확인이 끝나면 앱을 종료하고 `docker compose down`.

- [ ] **Step 5: 커밋** — `git commit -m "T01·T02 동시성 인수 테스트: 멱등 요청과 주문 중복 차단"`
