# Phase 2c 설계 — 다중 결제사 라우팅과 Circuit Breaker

2026-12-20 · 기준 문서: `~/Downloads/올리브영_통합결제플랫폼_아키텍처_제안서.pdf` p.10(GATEWAY ROUTING), p.18(T05), p.19(Phase 2)

## 1. 목적과 위치

이 프로젝트는 포트폴리오다. PDF p.10의 문장 "라우팅은 가용성을 위한 결정이고, 거래 복구는 정합성을 위한 결정이다"를 코드와 장애 테스트로 증명하는 것이 2c의 목적이다. 결제사 A가 장애일 때 **새 결제는 B로 우회**해 승인받고, **이미 A로 보낸 거래는 A에 조회**해 확정한다. A의 응답 유실을 실패로 오인해 B로 다시 승인하면 두 결제사가 모두 승인하는 이중 승인이 생기므로, "보내지 않았음이 확실한 경우에만 우회한다"는 경계가 설계의 중심이다.

| 단계 | 내용 | 검증 |
|---|---|---|
| 2a 복구 (완료) | 결제사 조회, 복구 작업 테이블과 작업자, 확정 미처리 계약 | T03, T04 |
| 2b 취소 (완료) | 카드 전액 취소, CANCELING 복구, 반영 실패 재예약·격리, 운영 API | T08a |
| **2c 라우팅·CB (이 문서)** | Mock B, 라우팅 정책, 결제사별 Circuit Breaker·Bulkhead, 연결 실패 우회 | T05 |

2c가 끝나면 PDF 로드맵의 Phase 2(회복 및 라우팅)가 완료된다.

## 2. 목표 · 비목표 · 반목표

**목표**
- 두 번째 Mock 결제사 B를 띄우고 승인·조회·취소가 A와 같은 계약으로 동작한다.
- 라우팅 정책(정책 버전 × 카드 유형 × 채널 → 결제사 우선순위)을 DB에 두고 메모리에 캐시한다. 시도마다 당시 정책 버전을 저장한다.
- 결제사별 Circuit Breaker와 Bulkhead로 장애 결제사를 피한다. 정상 승인 거절은 장애율에서 뺀다.
- A에 **TCP 연결 자체가 되지 않은** 승인은 같은 결제 안에서 다음 결제사로 다시 보낸다.
- 원거래 결제사의 회로가 열려 있으면 취소를 접수하기 전에 503으로 거절한다.
- T05를 인수 테스트로 검증한다.

**비목표**
- 실제 카드 BIN이나 전문 규격(PDF p.10 "실제 카드 BIN/전문 규격은 사용하지 않는다"). 카드 유형은 요청의 가상 값이다.
- 분산 인스턴스 간 Circuit Breaker 상태 공유, Redis 정책 캐시(PDF "Redis는 … 요구가 입증되면 도입").
- 정책 관리 운영 API. 정책 변경은 마이그레이션 또는 SQL로 한다.
- 지표(Micrometer)와 대시보드 → Phase 5.
- 취소 요청의 연결 실패 우회. 취소는 원거래 결제사로만 갈 수 있어 우회할 곳이 없다(9절).

**반목표 (기능이 동작해도 이것이 생기면 실패다)**
- 응답 timeout·응답 이후 오류가 난 승인을 다른 결제사로 다시 보내는 것. 이중 승인 위험이며 T03의 "B 승인 0회"를 깬다.
- 외부로 보내기 전에 SENDING 시도와 복구 작업이 커밋되지 않은 호출. 응답이 유실되면 무엇을 조회할지 기록이 없다.
- 복구 작업이 새 승인·취소를 보내는 것(2a·2b의 "복구는 조회만" 원칙).
- 회로가 열린 결제사의 조회를 막아 미확정 거래 확정이 늦어지는 것.

## 3. 제약

- 불변식 I-01~I-06(`docs/spec/decisions.md`)을 그대로 지킨다. 특히 카드 승인 1회·원장 1회, 미확정은 조회로만 확정.
- 2a의 순서 원칙: TX1(시도 SENDING + 복구 작업 커밋) → 트랜잭션 밖 결제사 호출 → TX2(결과 반영). 결제사 호출 중에는 DB 락·커넥션을 잡지 않는다.
- 락 순서 Payment → Leg → Attempt → recovery_task. 결제 패키지는 `recovery`, `ops`를 import하지 않는다.
- authToken은 저장하지 않는다. 우회 호출은 같은 요청 처리 중 메모리에 있는 값을 쓴다.
- 기존 API 계약을 깨지 않는다. 새 요청 필드는 선택이고, 기존 멱등 키 재요청의 해시 비교 결과가 바뀌지 않아야 한다.
- 결제사 이름 규칙(`^[A-Za-z0-9_-]{1,16}$`, `CANCEL` 예약)은 그대로다.

## 4. 접근 방식

| 방식 | 동작 | 판단 |
|---|---|---|
| **① 결제 서비스가 시도마다 기록 (채택)** | TX1에서 A 시도를 SENDING으로 저장하고 호출한다. "보내지 않음" 결과면 TX2'에서 A 시도를 NOT_SENT로 닫고 B 시도를 SENDING으로 만들며 복구 작업을 붙인다(한 트랜잭션). 커밋 후 B를 호출하고 결과는 TX2에서 반영한다 | 2a 원칙(보내기 전에 기록)이 우회 호출에도 그대로 적용된다 |
| ② 게이트웨이 내부 재시도 | 라우팅 게이트웨이가 A 실패 시 내부에서 곧바로 B를 호출한다 | 배제. B로 보내는 순간 DB에 B 시도가 없어, B 응답이 유실되면 복구할 수 없다 |
| ③ 복구 작업이 재전송 | 연결 실패 결제를 202로 응답하고, 복구 작업이 B로 보낸다 | 배제. 복구가 새 승인을 보내게 되어 "복구는 조회만" 원칙과 부딪치고, 고객은 즉시 결과를 받지 못한다 |

사용자 결정(2026-12-20): 정책은 PDF대로 DB 정책 테이블 + 캐시(①안), 연결 실패까지 우회(ⓑ안), 회로가 열린 결제사로의 취소는 접수 전 503(㉡안), 구현은 방식 ①.

## 5. 설계

### 5.1 Mock B

- Mock 이미지는 그대로 쓰고 인스턴스를 하나 더 띄운다. `MOCKPG_PROVIDER_ID=B`, DB는 `mockpg_b`(A는 `mockpg`). 두 Mock은 기록을 공유하지 않는다.
- `docker-compose.yml`에 `mock-gateway-b`(호스트 포트 8092)를 추가하고, `local` 프로필에 `payment.gateway.providers.B.base-url`을 넣는다.
- 테스트 기반(`IntegrationTest`)에 B 컨테이너를 추가하고 `payment.gateway.providers.B.base-url`을 등록한다. `MockGatewayClient`는 결제사를 지정해 통계·리셋·시계·장애 주입을 호출할 수 있게 한다. 테스트마다 A와 B를 모두 리셋하고 시계를 맞춘다.
- Mock 쪽 코드 변경은 필요할 때만 한다(예: 결제사 ID가 응답·외부 거래 ID에 이미 반영되는지 확인).

### 5.2 라우팅 정책

**스키마 (V5)**

```
route_policy_version
  version        VARCHAR(32)  PK          -- 예: '2026-12-20.1'
  active         BOOLEAN      NOT NULL
  created_at     DATETIME(6)  NOT NULL
  -- active = TRUE 행은 최대 1개 (생성 컬럼 + 유일 제약 등으로 DB에서 강제)

route_policy_rule
  id             BIGINT       PK
  version        VARCHAR(32)  NOT NULL  FK → route_policy_version
  card_group     VARCHAR(16)  NOT NULL  -- 'GENERAL', 'PREMIUM' … 또는 '*'
  channel        VARCHAR(16)  NOT NULL  -- Channel 값 또는 '*'
  provider       VARCHAR(16)  NOT NULL
  priority       INT          NOT NULL  -- 작을수록 먼저
  U(version, card_group, channel, priority)
  U(version, card_group, channel, provider)
```

- PDF의 `RoutePolicy(policyVersion, cardGroup, channel, eligibleProviders)` 한 건이 `(version, card_group, channel)`로 묶인 규칙 행들이다.
- 정책 버전은 한 번 쓰면 바꾸지 않는다. 정책 변경은 새 버전을 넣고 `active`를 옮기는 것이다. 과거 시도가 기록한 버전으로 당시 경로 선택 근거를 재현할 수 있다(정산의 `policyVersion`과 같은 패턴).
- 시드: `2026-12-20.1` 활성. `('*','*') → [A, B]`, `('PREMIUM','*') → [B, A]`(정책에 따라 우선순위가 달라지는 것을 테스트로 보여 주는 예시).

**조회 규칙**
- 일치 순서: `(cardGroup, channel)` → `(cardGroup, '*')` → `('*', channel)` → `('*', '*')`. 처음 일치한 묶음의 결제사 목록을 priority 순으로 쓴다.
- 활성 버전에는 `('*','*')` 규칙이 반드시 있어야 한다. 그래서 어떤 요청이든 후보 목록이 나온다.

**캐시**
- 기동 시 활성 버전을 읽어 메모리에 둔다. 이후 주기적으로 다시 읽는다(기본 30초, `payment.routing.refresh-interval`).
- **정책은 불변 스냅샷으로 교체한다(설계 리뷰 P2-2).** 적재는 활성 버전을 한 번 읽고, 그 버전 값으로 규칙을 조회한다(활성 플래그를 다시 읽지 않는다). 검증을 마친 버전과 규칙을 하나의 불변 객체로 묶어 참조 하나를 원자적으로 바꾼다. 갱신이 실패하면 이전 객체를 그대로 쓴다. 그래서 한 스냅샷 안에서 버전과 규칙이 섞이지 않는다.
- 운영자의 정책 전환(기존 버전 `active = FALSE`, 새 버전 `active = TRUE`)은 **한 DB 트랜잭션**에서 한다. 활성 버전이 0개나 2개인 순간이 커밋되지 않는다.
- 적재 검증: 활성 버전이 정확히 하나, `('*','*')` 규칙 존재, 규칙의 모든 결제사가 `payment.gateway.providers`에 설정돼 있음. 기동 시 검증 실패는 기동 실패다. 주기 갱신의 검증 실패는 기존 캐시를 유지하고 ERROR 로그를 남긴다(값 없이 버전과 사유만).
- 테스트는 정책 행을 직접 넣고 캐시를 즉시 다시 읽는 수단을 쓴다(테스트 전용 빈 또는 공개 메서드, 구현자 판단).

**코드 위치**: PDF 패키지 구조대로 `com.paymentlab.gateway.routing`. 결제 패키지는 라우터 포트(인터페이스)만 안다.

### 5.3 결제 요청의 카드 유형

- 결제 요청에 선택 필드 `cardGroup`을 추가한다. 형식 `^[A-Z0-9_]{1,16}$`, 없으면 `GENERAL`. `*`는 요청 값으로 쓸 수 없다.
- 멱등 해시: `cardGroup`을 `GENERAL`로 정규화한 뒤, **GENERAL이 아닐 때만** 해시 입력에 넣는다. 그래서 2c 이전에 저장된 멱등 행을 같은 요청으로 재요청하면 해시가 그대로 일치하고, 같은 키로 다른 카드 유형을 보내면 409 `IDEMPOTENCY_KEY_REUSED`다.
- `cardGroup`은 `payment.card_group VARCHAR(16) NOT NULL DEFAULT 'GENERAL'`에 저장한다(V5). 시도의 정책 버전만으로는 같은 버전 안의 어느 규칙 묶음(`('*','*')`인지 `('PREMIUM','*')`인지)이 선택됐는지 알 수 없으므로, 경로 근거 재현(5.2)에 카드 유형이 필요하다. 2c 이전 행은 기본값 `GENERAL`이 되며, 이 행들은 시도의 `route_policy_version`이 NULL이라 정책 없이 고른 경로임이 구분된다. 응답에는 넣지 않는다.

### 5.4 시도에 남기는 경로 정보

`payment_attempt`에 컬럼을 추가한다(V5).

| 컬럼 | 의미 |
|---|---|
| `route_policy_version VARCHAR(32) NULL` | 승인 시도를 고를 때 쓴 정책 버전. 2c 이전 행과 취소 시도는 NULL(취소는 정책이 아니라 원거래 결제사로 간다) |
| `not_sent_reason VARCHAR(32) NULL` | NOT_SENT가 된 이유: `CONNECT_FAILED`, `CIRCUIT_OPEN`, `BULKHEAD_FULL`, `CONFIRMED_NOT_PROCESSED`(2a·2b의 결제사 확정 미처리) |

- 기존 NOT_SENT 행(승인·취소 모두)은 `CONFIRMED_NOT_PROCESSED`로 채운다. NOT_SENT이면 `not_sent_reason`이 반드시 있다(DB 체크 제약).
- NOT_SENT의 근거가 둘이 된다. `AttemptResultApplier`의 근거–상태 짝(지금은 "CONFIRMED_NOT_PROCESSED는 NOT_SENT")을 넓혀, 새 `FailureEvidence` 값 `ALL_ROUTES_NOT_SENT`(아래 5.7)도 NOT_SENT와 짝짓는다. 결제 행에 실패 사유 컬럼은 추가하지 않는다. 실패 이유는 시도들의 `not_sent_reason`으로 남는다.
- 같은 Leg의 시도는 `attempt_no`로 순서가 남는다. 우회한 결제는 "1번 A NOT_SENT(CONNECT_FAILED) → 2번 B SUCCEEDED"로 읽힌다.

### 5.5 Circuit Breaker와 Bulkhead

- Resilience4j(PDF p.15 기술 선택). 결제사마다 CircuitBreaker 하나, Bulkhead(세마포어) 하나. 인스턴스 이름은 결제사 이름이다.
- 기본값(가상값, `payment.gateway.resilience.*`로 덮어쓰기 가능):

| 항목 | 값 |
|---|---|
| 슬라이딩 윈도 | 호출 수 기준 20 |
| 최소 호출 수 | 10 |
| 장애율 임계 | 50% |
| OPEN 유지 | 30초 |
| HALF_OPEN 허용 호출 | 3 |
| OPEN → HALF_OPEN 자동 전이 | 켬 (`automaticTransitionFromOpenToHalfOpenEnabled = true`) |
| Bulkhead 동시 호출 | 20, 대기 0 |

- **보호 대상은 승인 호출뿐이다.** 결과 집계:

| 승인 결과 | 집계 |
|---|---|
| Approved, Declined (정상 응답) | 성공 |
| Unknown (응답 timeout, 5xx, 형식 오류 등 모든 사유) | 실패 |
| NotSent(CONNECT_FAILED) | 실패 |
| NotSent(CIRCUIT_OPEN), NotSent(BULKHEAD_FULL) | 집계하지 않음(호출하지 않았다) |

- **자동 전이가 필요한 이유(설계 리뷰 P1-1)**: 라우터는 OPEN 결제사를 후보에서 빼고, 취소는 회로 상태만 읽고, 조회는 회로를 거치지 않는다. Resilience4j 기본값(자동 전이 꺼짐)에서는 OPEN 유지 시간이 지나도 **허가 요청이 와야** HALF_OPEN이 되므로, OPEN 결제사에 허가를 요청할 호출이 영영 없어 회로가 계속 OPEN으로 남는다. 자동 전이를 켜면 OPEN 유지 시간(30초)이 지난 뒤 트래픽 없이 HALF_OPEN이 되고, 이후 승인 결과로 CLOSED·OPEN이 정해진다.
- `FORCED_OPEN`(운영자·테스트가 강제로 연 상태)은 자동 전이 대상이 아니다. 강제 해제 전까지 열려 있다.
- HALF_OPEN에서 승인은 후보로 남고, 허용된 3건까지만 실제로 호출된다. 취소는 HALF_OPEN이면 진행한다(5.8).
- 호출 직전에 회로 허가를 얻고, 이어서 Bulkhead 자리를 얻는다. 회로 허가를 얻은 뒤 Bulkhead가 거절하면 회로 허가를 반납한다(HALF_OPEN 허용 수가 새지 않게).
- **허가 거절의 분류(설계 리뷰 P2-1)**: HALF_OPEN 허용 수 소진을 포함한 모든 회로 허가 거절(`CallNotPermittedException`)은 `NotSent(CIRCUIT_OPEN)`, Bulkhead 포화는 `NotSent(BULKHEAD_FULL)`이다. 둘 다 회로의 성공·실패 통계에 넣지 않는다.
- **조회(승인·취소)는 막지도 집계하지도 않는다.** 미확정 확정이 늦어지면 안 되고, 조회 빈도는 이미 복구 백오프로 제한돼 있다.
- **취소**는 Bulkhead를 쓰지 않고 집계하지도 않는다. 원거래 결제사의 회로 상태만 본다(5.8).
- 회로 상태 전이(CLOSED↔OPEN↔HALF_OPEN)는 WARN 로그로 남긴다(결제사, 이전·다음 상태).
- 상태는 인스턴스 메모리에 있다. 인스턴스가 여러 개면 각자 판단한다(비목표).

### 5.6 어댑터의 "보내지 않음" 판정

- 승인 포트 결과에 `GatewayResult.NotSent(reason)`를 추가한다. 승인에서만 쓴다.
- `HttpPaymentGateway.authorize`의 통신 예외를 원인 체인으로 나눈다.
  - **NotSent(CONNECT_FAILED)**: `java.net.http.HttpConnectTimeoutException`, `java.net.ConnectException`, `java.net.UnknownHostException` 등 **연결이 성립하기 전** 실패.
  - **Unknown**: 그 밖의 모든 통신 실패. 특히 `HttpTimeoutException`(응답 대기 timeout)은 Unknown이다. `HttpConnectTimeoutException`이 `HttpTimeoutException`의 하위 타입이므로 **연결 timeout을 먼저** 판정한다.
- 연결 성립 뒤의 모든 실패(요청 쓰기 중 끊김 포함)는 Unknown이다. 요청이 일부라도 나갔을 수 있기 때문이다.
- HTTP 클라이언트가 POST를 자동 재전송하지 않는지 확인하고 테스트로 고정한다(재전송이 있으면 "연결 실패"가 실제로는 두 번째 연결의 실패일 수 있다).
- 회로 허가 거절과 Bulkhead 거절은 래퍼가 `NotSent(CIRCUIT_OPEN)`, `NotSent(BULKHEAD_FULL)`로 돌려준다.

**운영 전제(문서화)**: "연결 실패 = 요청이 결제사에 도달하지 않음"은 앱과 결제사가 **직접 연결**일 때만 참이다. 중간에 L7 프록시·로드밸런서가 있으면 앱의 연결 성공·실패가 결제사 도달 여부를 말해 주지 않는다. 그런 구성을 위한 설정 `payment.gateway.connect-failure-as-not-sent`(기본 true)를 둔다. 2a의 "결제사 승인 기록 보존 전제"와 같은 방식으로 README와 decisions.md에 적는다.
- **false이면 연결 실패를 NotSent로 분류하지 않는다.** 어댑터가 2b까지와 같이 Unknown을 돌려주고, 결제는 202 UNKNOWN → 복구 조회로 정리된다. 우회만 끄고 NotSent로 두면, 후보가 하나뿐일 때 시도가 NOT_SENT로 닫히고 결제가 즉시 FAILED가 되어 주문이 풀린다. 실제로는 도달했던 요청이라면 새 키 재결제로 이중 승인이 생기므로, 분류 자체를 바꾼다.
- `CIRCUIT_OPEN`·`BULKHEAD_FULL`은 호출을 시작하지 않은 것이 앱 안에서 확실하므로 이 설정과 무관하게 항상 NotSent이고 우회한다.

### 5.7 결제 흐름

```
pay(command)
  TX1: 주문 잠금 → 멱등 조회(재생이면 기존 응답) → 입력 검증 → 활성 결제 검사   // 기존 순서 그대로
       후보 = 라우터.후보(cardGroup, channel)        // 메모리 캐시·회로 상태만 본다(I/O 없음)
              중 회로 OPEN·FORCED_OPEN이 아닌 결제사
       후보 없음 → 503 PROVIDER_UNAVAILABLE 예외 → TX1 롤백(아무것도 저장하지 않음)
       시도#1(후보[0], 정책 버전) SENDING + 복구 작업     // 기존 흐름에 provider·버전만 바뀜
  loop:
    결과 = 보호된 게이트웨이.authorize(요청)            // 트랜잭션 밖
    결과가 NotSent 이고 남은 후보가 있으면:
      TX2': 시도#k NOT_SENT(사유) + 그 복구 작업 DONE
            시도#k+1(다음 후보) SENDING + 복구 작업, leg.active = #k+1
      다음 후보로 continue
    TX2: 기존 결과 반영(NotSent이고 남은 후보가 없으면 NOT_SENT 확정 → 결제 FAILED)
```

- **정책 고정(설계 리뷰 P2-2)**: TX1에서 정책 스냅샷을 한 번 읽어 정책 버전과 후보 순서를 정하고, 그 결제가 끝날 때까지 메모리에 들고 간다. TX2'는 정책을 다시 읽지 않고 남은 후보의 회로 상태만 다시 본다. 같은 결제의 모든 승인 시도는 같은 `route_policy_version`을 갖고, 진행 중인 결제에는 새 정책을 적용하지 않는다.
- **남은 후보**: 시작 시 정한 후보 목록에서 아직 시도하지 않은 결제사. TX2' 직전에 회로가 OPEN이 된 결제사는 건너뛴다. 결제당 최대 시도 수는 후보 수다.
- **TX2'의 검사**: 2b의 `AttemptLocker`와 같은 순서로 Payment → Leg → Attempt → 작업을 잠근다. 시도가 SENDING이고, 이 요청이 만든 시도이며, 복구 작업이 PENDING이고 선점되지 않았을 때만 우회한다. 아니면(예: 오래 멈춘 사이 작업자가 작업을 선점) 우회하지 않고 현재 상태로 응답한다. 이 경우 복구가 조회로 정리한다.
- **503의 우선순위**: 후보 검사는 TX1 안에서 멱등 재생·입력 검증·활성 결제 검사 **뒤에** 한다. 그래서 장애 중에도 같은 키 재요청은 저장된 결과로, 없는 주문은 404로, 금액 불일치·활성 결제는 기존 오류로 응답한다. 503은 "새 결제를 만들려 했으나 보낼 곳이 없다"는 경우에만 나간다.
- **모든 후보가 NotSent**: 마지막 시도를 NOT_SENT로 닫고 결제는 FAILED(근거 `FailureEvidence.ALL_ROUTES_NOT_SENT`), 응답은 기존 규칙대로 201 FAILED다. 응답 형식은 바꾸지 않으며 실패 이유는 시도들의 `not_sent_reason`으로 확인한다.
- 이 계약에는 **외부 호출이 한 번도 없었던 경우**도 들어간다(설계 리뷰 P2-1). TX1 시점에는 후보가 있었지만 호출 직전에 모든 후보가 HALF_OPEN 허가 소진이나 Bulkhead 포화로 거절된 경우다. 결제·멱등 행이 이미 커밋됐으므로 503이 아니라 201 FAILED이고, 주문의 활성 결제가 풀린다. 같은 키 재요청은 FAILED 재생이고, 다시 결제하려면 새 키가 필요하다.

| 상황 | 응답 | 같은 키 재요청 |
|---|---|---|
| TX1에서 후보 없음(모든 회로 OPEN) | 503, 결제·멱등 행 없음 | 다시 처리된다 |
| TX1 이후 모든 후보가 NotSent(연결 실패, 허가 거절, Bulkhead 포화) | 201 FAILED, 주문 활성 결제 해제 | FAILED 재생. 재결제는 새 키 | 주문의 활성 결제는 기존 FAILED 처리와 같이 풀려 새 키로 재결제할 수 있다.
- **우회 도중 같은 키 재요청**: 기존 규칙대로 현재 상태(PROCESSING)로 202다.
- **프로세스가 TX2'와 B 호출 사이에 죽으면**: B 시도는 SENDING으로 남고 복구 작업이 B에 조회한다. 기록이 없으므로 유효 기한 뒤 `NOT_PROCESSED` → FAILED로 확정된다(2a 계약 그대로). 이중 승인은 없다.
- 결제 생성 응답 형식은 바꾸지 않는다.

### 5.8 취소

- 회로 검사는 취소 TX1 **안에서**, 기존의 멱등 재생과 상태 판정(이미 CANCELED·CANCELING이면 기존 응답, 취소할 수 없는 상태면 409 `PAYMENT_NOT_CANCELABLE`) **뒤에**, 취소 시도를 만들기 직전에 한다. 원거래 결제사는 Leg를 잠근 뒤 `findAuthorizationReferenceByLegId`로 **승인 원장에 연결된 시도**를 읽어 `reference.provider()`로 정한다(설계 리뷰 P1-2). 활성 시도로 정하면 안 된다. 취소가 확정 미처리되면 Leg는 APPROVED로 돌아가지만 활성 시도는 NOT_SENT 취소 시도를 그대로 가리키기 때문이다(`PaymentLeg.restoreApproved`). 회로 검사를 통과하면 같은 참조의 provider와 extTxId로 취소 요청을 만든다(지금 2b 코드와 같은 참조를 쓴다). 회로가 `OPEN` 또는 `FORCED_OPEN`이면 503 `PROVIDER_UNAVAILABLE` 예외로 TX1을 롤백한다. 취소 시도·멱등 행을 만들지 않으므로 같은 키로 나중에 다시 요청할 수 있다.
- 따라서 UNKNOWN 결제(승인 미확정)의 취소는 회로와 무관하게 기존대로 409, 같은 키 재요청은 기존대로 재생이다.
- HALF_OPEN·CLOSED이면 기존 2b 흐름 그대로다. 취소는 회로 허가를 얻지 않으므로 HALF_OPEN 허용 수를 쓰지 않는다. 확인과 결제사 호출 사이에 회로가 열리는 경합은 그대로 보낸다(2b 흐름이 결과를 처리한다).
- 회로가 OPEN이어도 자동 전이(5.5)로 30초 뒤 HALF_OPEN이 되므로, 결제사가 정상화되면 승인 트래픽이 없어도 취소가 다시 가능해진다.
- 취소의 연결 실패는 2b대로 Unknown(CANCELING → 조회)이다.

### 5.9 오류 코드와 응답

| 상황 | 응답 |
|---|---|
| 승인할 수 있는 결제사가 없음(모든 후보 회로 OPEN) | 503 `PROVIDER_UNAVAILABLE`, 결제 미생성 |
| 모든 후보에서 NotSent | 201 FAILED(시도들의 `not_sent_reason`에 이유) |
| 원거래 결제사 회로 OPEN 중 취소 | 503 `PROVIDER_UNAVAILABLE`, 상태 변경 없음 |
| `cardGroup` 형식 오류 | 400 `INVALID_REQUEST` |

`Retry-After` 헤더는 넣지 않는다(9절).

### 5.10 로그

- 우회: INFO `결제사 우회` paymentId, attemptId(이전·다음), fromProvider, toProvider, reason.
- 회로 전이: WARN provider, from, to.
- 정책 적재 실패: ERROR version, 사유.
- authToken, 금액, 외부 거래 ID는 남기지 않는다(기존 규칙).

## 6. 테스트

**T05 인수 테스트**
1. A 회로 OPEN(실패를 쌓아 열거나 테스트에서 강제) → 새 결제 201 PAID. 시도 1건, provider B, 정책 버전 기록. Mock A 승인 0건, B 1건, AUTH 원장 1건.
2. A에 보낸 승인이 응답 timeout(Mock 지연 토큰)으로 UNKNOWN → 이후 A 회로 OPEN → 복구 작업이 **A에 조회**해 PAID. 그 결제의 B 승인 0건.
3. A 연결 거부(A를 닫힌 포트로 둔 결제사 설정) → 같은 결제에서 B로 우회해 201 PAID. 시도 #1 A NOT_SENT(CONNECT_FAILED), #2 B SUCCEEDED, 복구 작업 #1 DONE, AUTH 원장 1건.
4. A 응답 timeout → 202 UNKNOWN, **B 승인 0건**(3번과 대비).
5. 모든 후보 회로 OPEN → 503, 결제·멱등 행 0건. 같은 키 재요청이 정상 처리된다.

**단위·통합**
- 정책 조회 일치 순서, `('*','*')` 필수, 활성 버전 1개, 미설정 결제사 규칙의 적재 실패와 갱신 실패 시 기존 캐시 유지.
- `cardGroup=PREMIUM` → B 우선. `cardGroup` 생략과 `GENERAL` 명시가 같은 해시, 2c 이전 해시와 호환.
- 정상 거절을 임계 이상 반복해도 회로가 열리지 않는다. Unknown·연결 실패는 연다.
- Bulkhead가 차면 NotSent(BULKHEAD_FULL)로 다음 후보로 간다. 이때 HALF_OPEN 허가가 반납된다.
- 어댑터: 연결 거부·연결 timeout은 NotSent, 응답 timeout은 Unknown. POST 자동 재전송 없음.
- 모든 후보 NotSent → FAILED, 주문 활성 결제 해제.
- 503 우선순위: 회로가 모두 OPEN이어도 같은 키 재요청은 저장된 결과, 없는 주문은 404, 활성 결제는 기존 409. 취소도 CANCELED 재요청·UNKNOWN 결제는 기존 응답.
- `connect-failure-as-not-sent=false`: 연결 거부가 Unknown → 202, 시도 UNKNOWN, B 승인 0건.
- TX2' 경합: 복구 작업이 이미 선점된 상태면 우회하지 않는다. TX2'와 B 호출 사이 중단 → B 시도 SENDING이 조회로 정리된다.
- 취소: 원거래 결제사 회로 OPEN → 503, 결제 PAID 그대로, 취소 시도 0건. HALF_OPEN이면 진행.
- 조회는 회로 OPEN이어도 호출되고 회로 집계에 들어가지 않는다.
- 회로 상태는 테스트 사이에 초기화한다(공유 레지스트리).

**설계 리뷰 추가 시나리오**

| 우선순위 | 시나리오 | 기대 결과 |
|---|---|---|
| P1 | A를 실제 실패 누적으로 OPEN → 승인 트래픽 없이 OPEN 유지 시간 경과 | HALF_OPEN으로 자동 전이, A 승인 3건 성공 후 CLOSED |
| P1 | A·B 모두 OPEN으로 503 → 유지 시간 경과 | 수동 초기화 없이 같은 키 재요청이 새 결제로 승인된다 |
| P1 | 취소가 확정 미처리(PAID 복귀)된 뒤 새 키로 취소 | 원승인 결제사 OPEN이면 503, 새 취소 시도·멱등 행 0건. 회로 복구 후 같은 키로 원거래 취소 성공 |
| P1 | A 연결 실패 → B 승인 응답 유실 | 202 UNKNOWN, 복구 조회는 B에만, PAID 확정, AUTH 원장 1건 |
| P1 | A 연결 실패 → B 승인 성공 → 취소 | B의 원거래 ID로 B에 취소, A 취소 0건 |
| P2 | 모든 후보 Bulkhead 포화 | 외부 승인 0건, 각 시도 BULKHEAD_FULL, 201 FAILED, 같은 키 FAILED 재생 |
| P2 | 모든 후보 HALF_OPEN 허가 소진 | 외부 승인 0건, 거절은 회로 집계 제외, 진행 중이던 호출의 정상 완료로 회로가 CLOSED |
| P2 | A 시도와 TX2' 사이 정책 교체 | 그 결제의 두 시도는 같은 구버전·기존 후보 순서, 이후 새 결제는 새 정책 |

- 자동 전이 테스트는 `FORCED_OPEN`이 아니라 실제 실패 누적으로 연 일반 OPEN을 쓴다. 자동 전이는 실제 시간 기반 스케줄러로 동작하므로 테스트 설정의 OPEN 유지 시간을 짧게(예: 1초) 두고 상태 변화를 폴링으로 기다린다(고정 sleep 금지, 2b Task 9 L-2와 같은 원칙).

**회귀**: 기존 T01~T04, T08a와 2a·2b 테스트는 A 단독 정책(또는 시드 정책의 A 우선)에서 그대로 통과해야 한다.

## 7. 운영 문서

README와 decisions.md에 추가한다.
- 라우팅 정책 구조, 일치 순서, 정책 변경 절차(새 버전 삽입 → 한 트랜잭션에서 active 이동 → 최대 30초 뒤 반영, 진행 중 결제는 구버전 유지), 시도의 정책 버전과 결제의 카드 유형으로 경로 근거 확인.
- 회로·Bulkhead 기본값과 집계 기준, 상태 전이 로그.
- 회로 자동 전이: OPEN 30초 뒤 트래픽 없이 HALF_OPEN, HALF_OPEN에서 승인은 3건까지 호출해 결과로 CLOSED·OPEN 결정, 취소는 HALF_OPEN이면 진행(허가를 쓰지 않음). FORCED_OPEN은 자동으로 풀리지 않는다.
- 201 FAILED(모든 후보 NotSent)와 503(후보 없음)의 차이와 재요청 방법.
- 연결 실패 우회의 **직접 연결 전제**와 끄는 설정.
- 503 `PROVIDER_UNAVAILABLE`의 두 경우(승인 경로 없음, 취소 대상 결제사 회로 OPEN).
- Mock B 기동(compose).

## 8. 결정 기록

**사용자 결정**
- 라우팅 정책은 PDF대로 DB 정책 테이블 + 메모리 캐시, 시도에 정책 버전 저장.
- 연결 실패(연결 거부·연결 timeout)까지 같은 결제 안에서 다음 결제사로 우회. 응답 timeout은 우회하지 않는다.
- 원거래 결제사 회로가 열려 있으면 취소는 접수 전 503.
- 구현 방식 ①(결제 서비스가 시도마다 기록).

**설계자 판단 (틀리면 바꿀 수 있는 것)**
- `cardGroup`은 선택 필드, 기본 `GENERAL`, GENERAL이 아닐 때만 해시에 포함.
- Resilience4j, 결제사별 CB·Bulkhead, 5.5의 기본값.
- 조회는 CB로 막지 않고 집계하지 않는다. 취소는 회로 상태만 보고 Bulkhead·집계에서 뺀다.
- 정책 캐시 30초 주기 갱신, 갱신 실패 시 기존 캐시 유지.
- 직접 연결이 아닌 배포를 위해 `connect-failure-as-not-sent=false`면 연결 실패를 Unknown으로 분류한다(우회만 끄지 않는다). 회로·Bulkhead 거절 우회는 항상 켜져 있다.
- 503 검사는 멱등 재생·입력 검증·상태 판정 뒤, TX1 안에서 한다.
- 모든 후보 NotSent의 실패 근거는 새 `FailureEvidence` 값이고, 결제 행에 사유 컬럼을 추가하지 않는다.
- `payment.card_group`을 저장한다(경로 근거 재현에 필요). 2c 이전 행은 `GENERAL`.
- 설계 리뷰(2026-12-20) 반영: 회로 자동 전이 켬, 취소 결제사는 승인 원장 참조로 결정, 허가 거절 전체 NotSent는 201 FAILED, 정책은 불변 스냅샷으로 교체하고 결제 단위로 고정.
- 시드 정책에 `PREMIUM → [B, A]` 예시 규칙.

## 9. 이월

- 취소 연결 실패의 NOT_SENT 판정(지금은 Unknown → 조회로 정리).
- `Retry-After` 헤더, 정책 관리 운영 API.
- 결제사·채널별 승인율·지연 지표와 회로 상태 지표 → Phase 5.
- 분산 인스턴스의 회로 상태 공유, Redis 정책 캐시.
- M-6 FK(`idempotency_request.payment_id`, `orders.active_payment_id`) → Phase 3 시작 전(2b 이월 그대로).
