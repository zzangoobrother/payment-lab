# 운영 안내

앱을 띄우고, 쓰고, 문제가 생겼을 때 대응하는 절차다. 명령과 경로는 저장소 루트를 기준으로 한다. 프로젝트 소개는 [README](../README.md)를 본다.

## 사전 요구사항

- JDK 21 (Gradle toolchain이 요구)
- Docker (테스트의 Testcontainers와 로컬 실행의 MySQL·Mock Gateway)

## 테스트

```bash
./gradlew test
```

세 모듈(결제 앱, `mock-gateway`, `order-service`)의 테스트를 모두 돈다. 결제 앱의 테스트는 두 jar를 먼저 만들고 Docker로 MySQL, Mock Gateway, 주문 서비스 컨테이너를 띄워 실행한다.

## 로컬 실행

프로젝트 루트에서 순서대로 실행한다.

```bash
# 1. Mock Gateway와 주문 서비스 jar 빌드 (각 Dockerfile이 build/libs의 jar를 복사한다)
./gradlew :mock-gateway:bootJar :order-service:bootJar

# 2. 비밀값 (컨테이너와 앱을 띄우기 전에 설정한다. 아래 "두 서비스의 비밀값과 주소")
#    결제 API의 두 값은 서로 달라야 한다. 같으면 앱이 기동하지 않고, 비우면 그 채널의 요청이 모두 401이다
export PAYMENT_ONLINE_TOKEN='<충분히 긴 임의 문자열>'
export PAYMENT_POS_TOKEN='<위와 다른 충분히 긴 임의 문자열>'
export ORDER_CLIENT_TOKEN='<임의 문자열>'
export PAYMENT_ORDER_REGISTRATION_TOKEN='<임의 문자열>'
export ORDER_PAYMENT_EVENT_TOKEN='<임의 문자열>'
export PAYMENT_ORDER_SERVICE_URL='http://localhost:8070'

# 3. MySQL(3306), Mock Gateway A(8091)·B(8092), 주문 서비스(8070) 기동
#    MySQL healthcheck(TCP 접속·인증)를 통과한 뒤에만 나머지가 시작된다(depends_on: service_healthy)
docker compose up -d --build

# 4. 앱 기동 (local 프로파일이 MySQL과 Mock Gateway 주소를 설정한다)
./gradlew bootRun --args='--spring.profiles.active=local'
```

Mock Gateway는 승인 기록을 같은 MySQL의 별도 데이터베이스 `mockpg`에 저장한다. Mock이 기동할 때 자신의 Flyway(`mock-gateway`의 마이그레이션)로 `mockpg`와 `mock_authorization` 테이블을 만들므로(`createDatabaseIfNotExist=true`, 빈 볼륨에서도 별도 준비가 필요 없다) Mock을 재시작해도 승인 기록이 남아 조회에 답한다. 앱 데이터베이스(`payment_lab`)와 섞이지 않는다.

### 두 서비스의 비밀값과 주소

비밀값은 환경 변수로만 넣는다. 비어 있으면 그 방향의 요청이 모두 401이다.

| 환경 변수 | 주는 곳 | 쓰임 |
|---|---|---|
| `ORDER_CLIENT_TOKEN` | 주문 서비스 | 주문 API를 부르는 앞단의 `X-Client-Token` |
| `PAYMENT_ORDER_REGISTRATION_TOKEN` | 주문 서비스와 결제 앱 | 주문 → 결제 등록의 `X-Service-Token` |
| `ORDER_PAYMENT_EVENT_TOKEN` | 주문 서비스와 결제 앱 | 결제 → 주문 이벤트의 `X-Service-Token` |
| `PAYMENT_ORDER_SERVICE_URL` | 결제 앱 | 이벤트를 보낼 주문 서비스 주소. 사용자 정보와 쿼리가 없는 http(s) 주소 |

- compose의 주문 서비스는 `docker compose up`을 실행한 셸의 값을 받는다. **비밀값 없이 띄우면 주문 API가 모두 401이다.** `export`한 뒤 `docker compose up -d`를 다시 하면 컨테이너가 새 값으로 다시 만들어진다. 아래 `monitoring` 프로파일로 다시 띄울 때도 같은 셸에서 한다.
- 등록 비밀값만 주고 `PAYMENT_ORDER_SERVICE_URL`을 빠뜨리면 **이벤트가 쌓이기만 한다.** 전송 작업자가 돌지 않고 적체 지표와 알림도 없다. 앱이 기동할 때 `주문 등록은 받지만 payment.outbox.order-service-url이 비어 있어 결제 이벤트를 보내지 않습니다` WARN만 남는다. 주소를 넣고 다시 띄우면 밀린 것부터 나간다.
- 주소가 있는데 `ORDER_PAYMENT_EVENT_TOKEN`이 비었거나 주소 형식이 틀리면 앱이 기동하지 않는다.

### 주문 만들기

주문 서비스의 API로 만들면 결제 서비스에 등록까지 된다. 이렇게 만든 주문의 결제와 취소만 주문 서비스에 전달된다.

```bash
curl -i -X PUT http://localhost:8070/v1/orders/ONLINE/O-5001 \
  -H "X-Client-Token: $ORDER_CLIENT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"memberId":1,"amount":85000,"couponDiscount":5000,"items":[{"itemRef":"A","listAmount":60000,"productDiscount":6000},{"itemRef":"B","listAmount":40000,"productDiscount":4000}]}'

curl -i http://localhost:8070/v1/orders/ONLINE/O-5001 -H "X-Client-Token: $ORDER_CLIENT_TOKEN"
```

본문의 필드는 모두 필수이고 품목이 없으면 `items`는 빈 배열이다. 결제는 아래의 결제 API를 그대로 쓴다.

| 주문 API 응답 | 의미 |
|---|---|
| 201 / 200 | 새로 만들어 등록했다 / 같은 내용의 주문이 이미 있다 |
| 409 `ORDER_CONFLICT` | 같은 번호가 다른 내용으로 있다. 등록한 주문은 바꿀 수 없다 |
| 503 `PAYMENT_REGISTRATION_PENDING` | 등록 결과를 모른다. 같은 요청을 다시 보낸다 |
| 409 `REGISTRATION_REJECTED` | 결제가 거절했다. 새 주문 번호를 쓴다 |
| 400 `INVALID_REQUEST`, 422 `AMOUNT_MISMATCH` | 형식이 틀렸다 / 품목 합이 주문 금액과 다르다 |

### 결제 DB에 직접 넣기

주문 서비스 없이 결제만 시험할 때 쓴다. 이렇게 넣은 주문의 결제는 이벤트를 만들지 않는다.

```bash
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab payment_lab <<'SQL'
INSERT INTO orders (order_ref, channel, member_id, amount, created_at)
VALUES ('O-1001', 'ONLINE', 1, 80000, NOW(6));
SQL
```

### 결제 요청

결제 요청 (본문은 엄격 JSON: 중복 키·알 수 없는 enum·소수 금액은 400). `authToken`이 `mock-approve`/`mock-decline`/`mock-delay-<ms>`이면 Mock Gateway가 승인/거절/지연한다.

아래 `curl` 명령은 앱을 띄운 터미널이 아니면 위의 `export`를 같은 값으로 다시 해야 한다. 신원 헤더는 아래 "결제 API의 호출자"를 본다.

```bash
curl -i -X POST http://localhost:8080/v1/payments \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: key-0001' \
  -d '{"orderRef":"O-1001","channel":"ONLINE","legs":[{"method":"CARD","amount":80000}],"authToken":"mock-approve"}'
```

응답: 새 결제 최종 201, 비최종 202, 같은 키 재요청 최종 200·비최종 202, 같은 키에 다른 내용 409. 멱등 키는 회원별로 구분한다(POS는 채널 전체에서 하나).

조회는 위 응답의 `paymentId`로 한다.

```bash
PAYMENT_ID=<결제 생성 응답의 paymentId>

curl -i http://localhost:8080/v1/payments/$PAYMENT_ID \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1'
```

## 결제 API의 호출자

`/v1/payments`와 그 아래의 모든 요청은 호출자의 신원을 요구한다. 호출자는 온라인 회원과 매장 단말 두 종류이며, 어느 비밀값을 보냈는지로 정한다(본문의 `channel`로 정하지 않는다).

| 헤더 | 값 |
|---|---|
| `X-Client-Token` | 채널별 비밀값. `PAYMENT_ONLINE_TOKEN` 또는 `PAYMENT_POS_TOKEN` |
| `X-Member-Id` | ONLINE 비밀값일 때 필수. 앞에 0이 없는 양의 10진수(`long` 범위) |
| `X-Terminal-Id` | POS 비밀값일 때 필수. 영문·숫자·`-`·`_` 1~64자 |

| 호출자 | 다룰 수 있는 거래 |
|---|---|
| 회원 | `channel`이 `ONLINE`이고 자기 회원 ID의 것 |
| 매장 단말 | `channel`이 `POS`인 것 전부(매장을 구분하지 않는다) |

**401 `UNAUTHENTICATED`**: 비밀값이 없거나 틀림, 신원 헤더가 없거나 형식이 틀림, 세 헤더 중 하나라도 두 번 이상 옴, 종류에 맞지 않는 신원 헤더가 함께 옴(ONLINE 비밀값에 `X-Terminal-Id` 등), 그 채널의 비밀값이 설정되지 않음. 어느 헤더가 문제인지는 알려 주지 않는다. 경로는 맞고 HTTP 메서드가 틀린 요청은 인증 전에 405가 될 수 있다.

신원을 자체 헤더로 받기 때문에, 공유 캐시가 다른 호출자의 응답을 돌려주지 않도록 결제 API의 모든 응답(401·404 포함, 인증 전에 끝나는 405는 제외)은 `Cache-Control: no-store`다.

**남의 거래는 404다.** 없는 거래와 같은 본문(생성은 `ORDER_NOT_FOUND`, 조회·취소는 `PAYMENT_NOT_FOUND`)이라 거래가 있는지 알 수 없다. 운영자는 앱 로그의 `소유권 거부: operation=..., caller=..., targetId=...` WARN으로 구분한다. `targetId`는 생성이면 주문 ID, 조회·취소면 결제 ID이고, 값이 있으면 대상이 실제로 있는 것이다. `targetId=null`은 생성 요청의 `channel`이 호출자의 채널이 아니어서 주문을 조회하지 않고 거부한 것이라, 주문이 있는지는 알 수 없다. 호출자의 채널로 요청했는데 대상이 없으면 이 로그가 남지 않는다.

**신뢰 경계.** 비밀값은 앞단(ONLINE 게이트웨이, 매장 서버)만 가진다. 회원의 기기나 단말에 두지 않는다. 앞단은 밖에서 들어온 세 헤더를 지우고, 자기가 인증한 회원 ID나 단말 ID로 다시 채워야 한다. 이 앱은 앞단이 보낸 ID가 맞는지 확인하지 못한다. 앞단은 이 프로젝트에 없으며, 아래 `curl` 예시는 앞단의 자리에서 보내는 것이다.

### POS 결제

```bash
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab payment_lab <<'SQL'
INSERT INTO orders (order_ref, channel, member_id, amount, created_at)
VALUES ('O-2001', 'POS', 1, 30000, NOW(6));
SQL

curl -i -X POST http://localhost:8080/v1/payments \
  -H "X-Client-Token: $PAYMENT_POS_TOKEN" -H 'X-Terminal-Id: T-01' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: pos-0001' \
  -d '{"orderRef":"O-2001","channel":"POS","legs":[{"method":"CARD","amount":30000}],"authToken":"mock-approve"}'
```

멱등 키의 범위가 단말을 구분하지 않으므로, 어느 단말이 결제하거나 취소했는지는 앱 로그로만 찾는다. 결제 ID로 검색한다.

```
POS 요청: operation=PAY, paymentId=5, terminalId=T-01, started=true
```

`operation`은 `PAY`·`CANCEL`이고, `started=true`가 그 작업을 새로 시작한 요청이다. 재생이나 이미 진행·완료된 취소를 만난 요청은 `started=false`다. `started=true`는 시작했다는 뜻이지 성공했다는 뜻이 아니다. 결제사가 거절해 새 키로 다시 취소하면 같은 결제에 `started=true`가 여러 줄 남는데, 로그에는 취소 시도 ID가 없어 시각과 순서를 `payment_attempt`의 취소 시도와 맞춰 봐야 한다. 결제를 정하기 전에 실패한 요청(4xx, 503)은 남지 않으며, 저장이 끝난 직후 로그를 쓰기 전에 앱이 죽어도 남지 않는다.

## 포인트

### 적립·잔액 조회 (운영 API)

인증 헤더는 아래 "운영 API"와 같다. 회원 ID는 양수만 받는다.

```bash
# 적립. expiresAt은 UTC ISO-8601, earnRef는 1~64자이며 같은 요청의 재전송을 구분한다
curl -i -X POST http://localhost:8080/v1/ops/points/earn \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"memberId":1,"amount":50000,"expiresAt":"2099-12-31T00:00:00Z","earnRef":"earn-0001"}'

# 잔액과 Lot 조회
curl -s http://localhost:8080/v1/ops/points/1 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

| 적립 응답 | 의미 |
|---|---|
| 201 | 새로 적립했다 |
| 200 | 같은 `earnRef`·같은 내용의 재전송(`expiresAt`은 마이크로초까지만 비교하고 그 아래는 버린다). 기존 결과를 돌려준다(`replayed: true`). 그사이 만료 시각이 지났어도 200이다 |
| 409 `EARN_REF_CONFLICT` | 같은 `earnRef`를 다른 회원·금액·만료 시각(마이크로초 절삭 후 비교)으로 보냈다 |
| 422 `POINT_BALANCE_LIMIT_EXCEEDED` | 적립 뒤 잔액이 `long` 범위를 넘는다 |
| 400 `INVALID_REQUEST` | 형식 오류, 0 이하 회원 ID·금액, 신규 적립인데 만료 시각이 현재 이후가 아님 |

인증 실패는 401이다. 조회는 계정이 없으면 0 잔액과 빈 Lot 목록으로 200이고, 0 이하 회원 ID는 400이다.

조회 응답의 `available`은 `balance − reserved`이고, `spendable`은 만료되지 않은(`expiresAt > 현재`) Lot의 `remaining − reserved` 합이다. **만료 배치는 아직 없어** 만료된 Lot의 잔액이 `balance`에 남으므로 `available`이 실제로 쓸 수 있는 금액보다 클 수 있다. 결제의 포인트 부족 판정은 `spendable` 기준이다.

### 복합결제와 포인트 단독 결제

`legs`는 CARD 단독, CARD와 POINT, POINT 단독 조합만 허용하며(배열 순서는 상관없어 `[POINT, CARD]`도 된다) 합계가 주문 금액과 같아야 한다. 포인트 단독이면 `authToken`을 생략한다. 주문은 "로컬 실행"의 방법으로 먼저 넣고(아래 예시는 100,000원과 20,000원, `member_id` 1), 포인트를 먼저 적립한다(위 예시의 50,000P).

```bash
# 복합결제: 카드 80,000 + 포인트 20,000
curl -i -X POST http://localhost:8080/v1/payments \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: key-0002' \
  -d '{"orderRef":"O-1002","channel":"ONLINE","legs":[{"method":"CARD","amount":80000},{"method":"POINT","amount":20000}],"authToken":"mock-approve"}'

# 포인트 단독 결제: 결제사를 호출하지 않고 바로 PAID
curl -i -X POST http://localhost:8080/v1/payments \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: key-0003' \
  -d '{"orderRef":"O-1003","channel":"ONLINE","legs":[{"method":"POINT","amount":20000}]}'
```

포인트는 결제 요청 때 예약하고, 카드 결과를 반영할 때 사용 확정(승인)하거나 해제(거절·미처리)한다. 카드가 미확정인 동안 예약은 유지된다.

| 결제 응답 | 의미 |
|---|---|
| 201 | 최종 상태(`PAID`·`FAILED`). 포인트 단독 결제는 201 `PAID` |
| 202 | 비최종(`PROCESSING`·`UNKNOWN`·`RECOVERING`). `RECOVERING`은 아래 "보상 취소" |
| 422 `INSUFFICIENT_POINTS` | 계정이 없거나 사용 가능 잔액·유효 Lot이 부족하다. 결제를 만들지 않으므로 같은 키로 다시 요청할 수 있다. 카드는 호출하지 않는다 |
| 400 `UNSUPPORTED_PAYMENT_METHOD` | 허용하지 않는 Leg 조합 |
| 400 `INVALID_REQUEST` | CARD Leg가 있는데 `authToken`이 없는 경우 등 형식 오류 |

그 밖의 응답(금액 불일치 422, 멱등 키 재사용 409, 503 등)은 카드 결제와 같다. 503은 CARD Leg가 있을 때만 해당한다.

## 취소 API

`POST /v1/payments/{id}/cancel`. `Idempotency-Key` 헤더가 필수이고 본문은 선택이다.

| 요청 | 뜻 |
|---|---|
| 본문 없음(0바이트) | 남은 것 전부를 취소한다 |
| `{"itemRefs":["B"]}` | 그 품목만 취소한다(부분 취소) |

품목을 고른 취소는 결제할 때 **금액 확정본**(품목마다 카드와 포인트 부담액을 확정해 저장한 것)이 만들어진 결제에서만 된다. 확정본은 주문에 품목(`order_item`)이 있을 때 생긴다. 카드 몫이 있으면 결제사에 그 금액만 취소하고, 포인트 몫은 만료가 늦은 적립분부터 복원한다. 복원한 적립분이 이미 만료됐으면 같은 트랜잭션에서 만료 처리한다. 카드 몫이 0인 취소(포인트 단독 결제 포함)는 결제사를 부르지 않고 바로 끝난다.

한 결제에서 **진행 중인 취소는 하나**다([ADR 0012](adr/0012-one-cancel-at-a-time.md)). 부분 취소가 끝나도 결제 상태는 `PAID`이고, 남은 것이 없으면 `CANCELED`다.

### 품목 주문 넣기와 호출 예

품목별 (`list_amount` − `product_discount`)의 합에서 `coupon_discount`를 뺀 값이 `orders.amount`와 같아야 한다. 다르면 결제가 422 `AMOUNT_MISMATCH`다.

```bash
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab payment_lab <<'SQL'
INSERT INTO orders (order_ref, channel, member_id, amount, coupon_discount, created_at)
VALUES ('O-3001', 'ONLINE', 1, 85000, 5000, NOW(6));
SET @order_id = LAST_INSERT_ID();
INSERT INTO order_item (order_id, item_ref, list_amount, product_discount)
VALUES (@order_id, 'A', 60000, 6000), (@order_id, 'B', 40000, 4000);
SQL
```

위 주문을 카드 65,000원, 포인트 20,000P로 결제하면(위 "복합결제와 포인트 단독 결제"의 형식) A는 카드 39,000원과 12,000P, B는 카드 26,000원과 8,000P로 확정된다.

```bash
PAYMENT_ID=<결제 생성 응답의 paymentId>

# 품목 B만 취소
curl -i -X POST http://localhost:8080/v1/payments/$PAYMENT_ID/cancel \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: cancel-0001' \
  -d '{"itemRefs":["B"]}'

# 남은 것 전부 취소(본문 없음)
curl -i -X POST http://localhost:8080/v1/payments/$PAYMENT_ID/cancel \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Idempotency-Key: cancel-0002'
```

### 본문 규칙

본문 검사는 결제 요청보다 엄격하다. 본문이 없으면 "전부 취소"라서, 본문을 잘못 읽으면 고객이 고르지 않은 것까지 취소되기 때문이다. 아래는 모두 400 `INVALID_REQUEST`이고 아무것도 바뀌지 않는다.

- `Content-Type`이 `application/json`과 맞지 않는 본문, `multipart/*` 요청
- `{}`, `null`, 빈 목록, `itemRefs` 말고 다른 필드, JSON 뒤에 붙은 값
- `itemRefs`가 100개를 넘거나 중복이 있거나, 빈 문자열·공백뿐인 값·64자를 넘는 값·짝 없는 서로게이트가 든 값
- 128KiB를 넘는 본문
- 0바이트로 읽혔지만 `Content-Length`가 0보다 크거나, 길이를 알 수 없는 폼 형식인 요청

병합 전 검토에서 `multipart/form-data`로 품목 하나를 보낸 요청이 빈 본문으로 읽혀 전액이 취소되는 것을 실제 HTTP 요청으로 찾았다. 설정(`spring.servlet.multipart.enabled: false`)과 코드에서 막았다. 이 설정은 켜지 않는다.

### 판정 순서

결제를 잠근 뒤 위에서부터 정한다. "대상"은 `itemRefs`의 품목이고, 본문이 없으면 아직 취소가 끝나지 않은 품목 전부다. 같은 키의 재생은 이 판정보다 먼저다.

| 순서 | 조건 | 응답 |
|---|---|---|
| 1 | 결제가 `PAID`·`CANCELING`·`CANCELED`가 아니다 | 409 `PAYMENT_NOT_CANCELABLE` |
| 2 | 본문이 없고 결제가 `CANCELED` | 200 |
| 3 | 확정본이 없는 결제에 `itemRefs`를 보냈다 | 409 `PARTIAL_CANCEL_NOT_SUPPORTED` |
| 4 | 확정본에 없는 품목이 있다(대소문자를 구분한다) | 422 `UNKNOWN_ITEM` |
| 5 | 대상의 낼 금액이 모두 0이다 | 422 `NOTHING_TO_CANCEL` |
| 6 | 대상과 품목 집합이 똑같은 취소가 진행 중이거나 완료됐다(낼 금액이 0인 품목은 빼고 비교) | 그 취소의 결과(202 또는 200). 새 취소를 만들지 않는다 |
| 7 | 다른 취소가 진행 중이다 | 409 `CANCEL_IN_PROGRESS` |
| 8 | 대상에 이미 취소한 품목이 있다 | 409 `ITEM_ALREADY_CANCELED` |
| 9 | 그 밖 | 취소를 시작한다 |

확정본이 없는 결제의 본문 없는 취소는 품목 대신 결제 전체가 대상이다. 진행 중이면 202다.

**낼 금액이 0인 품목**(할인으로 카드와 포인트 몫이 모두 0)은 혼자 취소할 수 없다. 낼 금액이 있는 품목과 함께 고르면 같이 취소된다. 고르지 않고 남겨 두면, 낼 금액이 있는 품목이 모두 취소되는 마지막 취소에 저절로 들어간다. 그 전에 A만 취소해 놓고 `["A","GIFT"]`(GIFT가 0원 품목)를 요청하면 6번에 해당해 **A의 취소 결과로 200**이 온다. GIFT는 취소되지 않은 채이고 마지막 취소에서 함께 취소된다. 품목이 취소됐는지는 상태 코드가 아니라 `items[].canceled`로 확인한다.

### 응답과 다음에 할 일

| 응답 | 의미 | 호출자가 할 일 |
|---|---|---|
| 200 | 이 취소가 완료됐다(본문 없는 요청이 이미 `CANCELED`인 결제를 만난 경우 포함). 결제는 보통 남은 것이 있으면 `PAID`, 없으면 `CANCELED`다. 다만 그사이 다음 취소가 시작됐으면 본문의 `status`는 `CANCELING`일 수 있다 | 없음. 이 취소의 성공은 상태 코드로 판단한다 |
| 202 | 이 취소가 처리 중이다(보통 `status: CANCELING`). 결제사 응답이 유실됐거나 아직 확정되지 않았다. 복구 작업자가 조회로 확정한다 | **같은 키**로 다시 보내거나 `GET /v1/payments/{id}`로 확인한다. 결제가 `PAID`로 돌아왔는데 그 품목이 `canceled: false`면 같은 키로 다시 보내 422를 확인한다 |
| 422 `CANCEL_REJECTED` | 이 취소 건이 결제사의 거절이나 미처리 확정으로 닫혔다(항상 명시적 거절은 아니다). 누적 취소액과 품목은 그대로다 | 다시 취소하려면 **새 키**. 취소 건에 연결된 같은 키는 계속 422다(V15 이전의 키는 아래 참고) |
| 409 `CANCEL_IN_PROGRESS` | 다른 품목의 취소가 진행 중이다 | 앞 취소가 끝난 뒤 다시 보낸다. **같은 키**를 써도 된다 |
| 409 `ITEM_ALREADY_CANCELED` | 대상에 이미 취소한 품목이 있다 | 조회해 남은 품목만 보낸다 |
| 409 `PARTIAL_CANCEL_NOT_SUPPORTED` | 확정본이 없는 결제다 | 본문 없이 전액 취소한다 |
| 422 `UNKNOWN_ITEM`, `NOTHING_TO_CANCEL` | 없는 품목, 낼 금액이 0인 대상 | 요청을 고친다 |
| 503 `PROVIDER_UNAVAILABLE` | 원거래 결제사의 회로가 열렸거나 설정에 없다. 카드 몫이 있는 취소만 해당한다 | 회복된 뒤 **같은 키**로 다시 보낸다 |
| 409 `PAYMENT_NOT_CANCELABLE` | `PROCESSING`·`UNKNOWN`·`RECOVERING`·`FAILED` 결제 | 취소할 수 없다. 미확정이면 확정된 뒤에 다시 확인한다 |
| 409 `IDEMPOTENCY_KEY_REUSED` | 같은 회원(POS는 채널 전체)의 취소 키를 다른 결제나 다른 품목 목록에 썼다(목록의 순서는 상관없다) | 새 키를 쓴다 |
| 400 `IDEMPOTENCY_KEY_REQUIRED` | `Idempotency-Key` 누락 또는 공백 | 키를 넣는다 |
| 400 `INVALID_REQUEST` | 본문 규칙 위반, 숫자가 아닌 paymentId, 100자를 넘는 키, 키 헤더 두 번 | 요청을 고친다 |
| 401 `UNAUTHENTICATED` | 신원 헤더가 없거나 틀림(위 "결제 API의 호출자") | 헤더를 고친다 |
| 404 `PAYMENT_NOT_FOUND` | 대상 결제가 없거나 호출자의 결제가 아니다 | paymentId를 확인한다 |

답을 받지 못했으면 **같은 키**로 다시 보낸다. 새 취소를 만들지 않고 그 키가 가리키는 취소 건의 상태로 답한다. 취소를 시작하기 전에 거절한 요청(409 `PAYMENT_NOT_CANCELABLE`·`PARTIAL_CANCEL_NOT_SUPPORTED`·`CANCEL_IN_PROGRESS`·`ITEM_ALREADY_CANCELED`, 422 `UNKNOWN_ITEM`·`NOTHING_TO_CANCEL`, 503)은 멱등 기록을 남기지 않는다.

**V15 이전에 만든 취소 키는 다르다.** 취소 건에 연결돼 있지 않아 **지금의 결제 상태**로 답한다. `CANCELED`면 200, `CANCELING`이면 202, `PAID`면 422다. 그래서 거절돼 422였던 키도 뒤에 다른 키의 취소가 진행 중이면 202, 전액 취소가 완료됐으면 200이 나온다. 이 200과 202는 옛 키의 취소가 성공했다는 뜻이 아니다.

### 응답 본문

결제와 각 Leg에 `canceledAmount`(누적 취소액)가 있고, 확정본이 있는 결제에는 `items`가 있다. 확정본이 없으면 `items` 필드 자체가 없다. `items[].canceled`는 그 품목의 취소가 **완료됐는지**이고 진행 중이면 `false`다. 위 예에서 B만 취소한 결과다.

```json
{"paymentId":1,"status":"PAID","amount":85000,"canceledAmount":34000,
 "legs":[{"method":"CARD","amount":65000,"status":"APPROVED","canceledAmount":26000},
         {"method":"POINT","amount":20000,"status":"APPROVED","canceledAmount":8000}],
 "items":[{"itemRef":"A","cardAmount":39000,"pointAmount":12000,"canceled":false},
          {"itemRef":"B","cardAmount":26000,"pointAmount":8000,"canceled":true}],
 "updatedAt":"2027-01-01T00:00:00.123456Z"}
```

오류 본문은 `{"code": "CANCEL_REJECTED", ...}`처럼 오류 코드와 고정 문구만 담고 금액과 결제사 거절 코드는 넣지 않는다.

## 복구 설정

앱은 응답이 유실되거나 TX2가 실패한 승인·취소를 `recovery_task`로 추적해 결제사에 조회하고 확정한다. 보상 취소(아래 "보상 취소")만은 작업자가 취소를 직접 보낸다. 설정은 `payment.recovery.*`이며 기본값은 다음과 같다.

| 설정 | 기본값 | 의미 |
|---|---|---|
| `enabled` | `true` | 결제사별 복구 루프 사용 여부. `false`면 복구 스레드가 하나도 뜨지 않는다. 통합 테스트는 `false`로 두고 `RecoveryWorker.runOnce`를 직접 호출한다 |
| `poll-interval` | `1s` | 폴링 주기. **결제사마다** 적용하며 앞 실행이 끝난 뒤부터 잰다 |
| `max-tasks-per-run` | `10` | 한 번 실행에서 처리할 최대 작업 수. **결제사마다** 적용한다. 이 수를 채웠고 결제사가 살아 있으면 쉬지 않고 다음 실행을 잇는다 |
| `probe-interval` | `30s` | 답하지 않는 것으로 보이는 결제사를 한 건만 조회(정찰)하는 간격이자, 살아 있는 결제사의 밀린 작업을 다시 확인하는 간격. 양수 |
| `task-lease` | `30s` | 작업 선점 유효 시간. 결제사별 connect + read timeout 최댓값보다 길어야 하며, 아니면 기동 시 WARN이 남는다 |
| `alert-after` | `30m` | 이 시간이 지나도 미확정이면 운영 로그에 WARN을 한 번 남긴다 |
| `max-apply-failures` | `3` | 연속 반영 실패(앱 쪽 결함)가 이 횟수에 닿으면 작업을 PARKED로 격리한다. 첫 실패 뒤 약 5초, 둘째 실패 뒤 약 15초(jitter 적용)에 재시도하고 셋째에 격리한다. 결제사 미확정과 정상 경합은 세지 않고, 반영 트랜잭션이 커밋되면 횟수는 0이 된다 |

보상 취소의 시도 상한은 `payment.compensation.max-attempts`(기본 `3`, 허용 `1`~`3`, 범위 밖이면 기동 실패)다.

## 배포 순서

**배포 순서(중단 배포).** 새 Mock은 `requestedAt`을 필수로 요구하므로(누락 시 400) 구버전 앱이 결제 유입을 유지한 채 Mock만 먼저 교체하면 구버전 요청이 모두 400으로 거절된다. 따라서 다음 순서로 중단 배포한다.

1. 신규 결제 유입을 차단하고, 진행 중인 승인 요청과 TX2가 모두 끝났는지 확인한다.
2. 기존 미확정 거래를 확인해 별도로 추적한다. 메모리 기록이 사라진 기존 거래는 새 DB에 기록이 없다는 이유만으로 실패 처리하지 않는다.
3. 새 Mock을 배포하고 DB 마이그레이션 완료와 준비 상태(`GET /admin/stats` 200)를 확인한다.
4. `requestedAt`을 전송하는 앱으로 교체하고, 구버전 인스턴스가 더 이상 승인 요청을 보내지 않는지 확인한 뒤 결제를 재개한다.

5. Phase 2a 복구 작업 배포 조건: Task 4(V3 스키마·도메인)와 Task 5(TX1 복구 작업 생성 연결)는 같은 배포 단위로 관리한다. TX1의 작업 생성이 연결되기 전에는 결제 유입을 재개하지 않는다.
6. 중간 버전(Task 4만 적용)으로 결제를 받은 DB는 아래 읽기 전용 SQL로 복구 작업 누락 여부를 확인한다. 결과가 0건이어야 한다.

   ```sql
   SELECT a.id, a.status, a.gateway_contract
   FROM payment_attempt a
   LEFT JOIN recovery_task t
     ON t.attempt_id = a.id AND t.task_type = 'INQUIRE_AUTHORIZATION'
   WHERE a.status IN ('SENDING', 'UNKNOWN') AND t.id IS NULL;
   ```

7. 누락이 있으면 기존 계약 버전(`gateway_contract`)을 보존한 채 누락된 조회 작업만 만드는 후속 마이그레이션을 검토한다. 적용 후 누락 0건과 기존 작업의 중복·변경 없음을 확인한다.

**Phase 5d 배포(`NO_RESPONSE`).** DB 마이그레이션은 없지만 복구 작업의 `last_outcome`에 새 값 `NO_RESPONSE`(결제사가 답하지 못함: 응답 타임아웃, 통신 오류, HTTP 5xx)가 생긴다. 옛 버전 앱은 이 값을 읽지 못한다.

- **배포:** 옛 버전 앱을 **모두 내린 뒤** 새 버전을 띄운다.
- **기동 점검이 넓어졌다.** 미확정(`SENDING`·`UNKNOWN`) 시도뿐 아니라 `PENDING` 복구 작업이 가리키는 시도의 결제사도 설정에 있어야 하고, 이름은 대소문자까지 같아야 한다. 아니면 기동이 실패한다. 배포 전에 아래 SQL의 결과가 모두 `payment.gateway.providers`에 같은 글자로 있는지 확인한다.

  ```sql
  SELECT provider COLLATE utf8mb4_0900_bin AS provider FROM payment_attempt
  WHERE status IN ('SENDING', 'UNKNOWN')
  UNION
  SELECT a.provider COLLATE utf8mb4_0900_bin FROM recovery_task t
  JOIN payment_attempt a ON a.id = t.attempt_id
  WHERE t.state = 'PENDING';
  ```

  없는 이름이 있으면 그 결제사를 같은 ID, 같은 원장으로 설정에 둔다(아래 "라우팅 정책"의 기동 점검). 기동에 실패했다면 메시지의 결제사 이름을 같은 방법으로 설정에 넣고 다시 띄운다. 데이터를 손으로 고치지 않는다.
- **배포 전에 저장된 `INQUIRY_FAILED`는 당기지 않는다.** 까닭을 알 수 없기 때문이다. 결제사 장애 중에 배포하면 그런 작업은 원래 예약된 시각까지(최대 약 6분) 기다린다.
- **되돌리기:** 새 버전 앱을 모두 내리고, 아래 SQL을 실행한 뒤 옛 버전을 띄운다.

  ```sql
  -- 새 버전 앱을 모두 내린 뒤, 옛 버전을 띄우기 전에 실행한다
  UPDATE recovery_task SET last_outcome = 'INQUIRY_FAILED' WHERE last_outcome = 'NO_RESPONSE';
  ```

  `state = 'PENDING'`으로 좁히지 않는다. 끝난(`DONE`) 작업과 격리된(`PARKED`) 작업에도 `NO_RESPONSE`가 남아 있을 수 있고, 옛 앱은 운영 API 등에서 그 행을 읽다가 실패한다.

무중단 배포가 필요하다면 먼저 구버전 요청을 처리하는 별도의 LEGACY 계약을 정의해야 한다. `requestedAt`이 없는 요청에 현재 시각을 채워 WINDOWED로 취급하지 않으며, 누락은 계속 400이다.

**Phase 3 마이그레이션(V6~V8).** V6은 `idempotency_request.payment_id`·`orders.active_payment_id`에 FK를 추가한다. 없는 결제를 가리키는 행이 있으면 실패하므로 원인을 확인해 수동으로 바로잡는다(두 번째 `ALTER TABLE`만 실패하면 첫 FK가 남는다. 남은 FK를 지우고 Flyway 이력을 복구한 뒤 다시 적용한다). V7은 포인트 테이블을 만들고, V8은 예약 금액·상태 제약을 더한다(기존 데이터가 어기면 실패).

**Phase 5a 마이그레이션(V13).** V13은 `ONLINE` 채널의 멱등 행(`idempotency_request.client_scope = 'ONLINE'`, 결제 생성·취소)을 결제의 회원 범위 `ONLINE:{memberId}`로 옮긴다. POS 행은 그대로다. **적용하기 전에 옛 버전 앱을 모두 내린다.** 내리지 않으면 적용 뒤에 옛 앱이 `'ONLINE'`으로 쓴 행을 새 앱이 찾지 못해, 같은 키의 재요청이 새 요청으로 처리된다. 이중 승인은 활성 결제 검사가 막지만, 재요청이 저장된 결과를 받지 못하고, `FAILED`로 끝난 결제의 재요청은 새 결제를 만든다. 거절로 PAID에 돌아온 취소를 같은 키로 다시 보내면 저장된 거절 대신 새 취소를 시작한다. 신원 헤더가 없는 기존 호출은 새 앱에서 모두 401이므로 호출하는 쪽도 함께 바꾼다.

**Phase 5b 마이그레이션(V14).** V14는 `reconciliation_issue`에 이슈가 `OPEN`이 된 시각(`opened_at`)과 인덱스 둘(`reconciliation_issue (opened_at, resolved_at)`, `point_reservation (status, created_at)`)을 더한다. **적용하기 전에 옛 버전 앱을 모두 내린다.** 옛 앱은 이 컬럼을 몰라, 새 앱이 끝낸 이슈를 옛 앱이 다시 열면 앞선 `opened_at`이 남아 끝나 있던 기간까지 처리시간에 들어간다. 기존 행의 `opened_at`은 비워 두며, 비어 있는 이슈는 평균 처리시간에서 빠진다.

Phase 5b부터 `/actuator/**`는 결제 API 포트(8080)에서 열리지 않고 관리 포트(8081)에서만 열린다. 8080의 `/actuator/health`를 보던 점검이 있으면 8081로 바꾼다. 다만 8081은 `127.0.0.1`에만 열려 **같은 호스트에서만 닿는다.** 다른 호스트의 로드 밸런서나 감시 도구가 점검한다면 주소를 바꿔야 하며, 그 전에 "지표와 알림 (Phase 5b)"의 "관리 포트와 주소" 절을 본다. 한 호스트에 앱을 둘 띄우면 `SERVER_PORT`뿐 아니라 `MANAGEMENT_SERVER_PORT`도 서로 다르게 줘야 한다.

**Phase 6b 배포(앱 `V15`, Mock `V5`).** 부분 취소를 담는 스키마다. V15는 **진행 중인 고객 취소(`CANCELING`)가 남아 있으면 실패한다.** 그런 결제에는 취소 건이 없어 새 코드가 이어받을 수 없다. 앱이 기동할 때 Flyway가 적용하므로 옛 앱을 모두 내린 뒤 새 앱을 띄운다.

1. Mock 결제사를 먼저 새 버전으로 올린다. 옛 Mock은 부분 취소를 `AMOUNT_NOT_FULL`로 거절한다.
2. 새 취소 요청을 앞단에서 막는다. 옛 앱은 복구 작업을 계속 돌리게 둔다.
3. 아래 읽기 전용 SQL의 결과가 0행이 될 때까지 기다린다.

   ```sql
   SELECT p.id AS payment_id, p.updated_at, t.id AS task_id, t.state, t.last_outcome, t.last_failure
   FROM payment p
   LEFT JOIN payment_leg l ON l.payment_id = p.id AND l.method = 'CARD'
   LEFT JOIN recovery_task t ON t.attempt_id = l.active_attempt_id AND t.task_type = 'INQUIRE_CANCELLATION'
   WHERE p.status = 'CANCELING';
   ```

4. 행이 남으면 까닭을 본다. `last_outcome = CANCEL_CONFLICT`는 기다려도 풀리지 않는다(아래 "CONFLICT 건의 운영자 대조"). `state = PARKED`는 원인을 없애고 재시도한다(아래 "격리(PARKED) 작업 점검 절차"). 앱에는 충돌을 확정하는 기능이 없으므로, **남은 건을 운영자가 결제사 기록과 대조해 정리하기 전에는 올릴 수 없다.** 보상 취소 중인 `RECOVERING` 결제는 막지 않는다.
5. 옛 앱을 모두 내리고 3의 SQL을 다시 실행한 뒤 DB를 백업하고 새 앱을 띄운다.

**V15가 실패했을 때.** 첫 문장이 `CANCELING`을 검사하므로 이 까닭(`chk_payment_v15_no_canceling`)의 실패라면 스키마는 바뀌지 않는다. 다만 MySQL은 DDL을 되돌리지 못해 Flyway 이력에 실패한 행이 남고, 그대로는 다시 적용되지 않는다. 원인을 없앤 뒤 이력을 정리한다. 저장소에는 Flyway 명령 도구가 없으므로 Flyway CLI의 `repair`를 쓰거나 아래처럼 실패한 행을 지운다.

```sql
DELETE FROM flyway_schema_history WHERE version = '15' AND success = 0;
```

첫 문장 **뒤에서** 실패했다면 앞 문장의 표와 열이 남아 있으므로 이력만 고쳐서는 안 된다. 백업에서 되돌린다.

**Phase 6c 배포(앱 `V16`).** 주문 등록 식별자와 `outbox_event`를 더한다. 기존 주문과 결제에는 이벤트를 만들지 않는다.

1. **이전 버전 앱을 모두 내린다.** 함께 돌면 이벤트 없이 결제를 확정한다.
2. DB를 백업한다.
3. 주문 서비스를 띄우고, 위 "두 서비스의 비밀값과 주소"의 값을 준 새 앱을 띄운다. 앱이 기동할 때 Flyway가 적용한다.

**적용한 뒤에는 이전 버전으로 되돌리지 않는다.** 이전 버전(6b)도 V16이 적용된 DB에서 그대로 뜬다. Flyway가 "DB의 버전이 더 새롭다"는 WARN만 남긴다. 그동안 한 결제와 취소는 오류 없이 이벤트가 빠진다.

그래도 되돌려야 하면 아래 순서로 한다. **요청만 막아서는 부족하다.** 복구 작업자는 기본으로 켜져 있어, 새 요청이 없어도 이전 버전이 미확정 결제와 취소를 이벤트 없이 확정한다.

1. 결제와 취소 요청을 앞단에서 막는다.
2. 새 버전을 띄운 채 아래 SQL의 세 수가 모두 0이 될 때까지 기다린다. 격리된 것은 저절로 줄지 않으므로 원인을 확인하고 운영자 재시도(`/retry`)로 정리한다("격리(PARKED) 작업 점검 절차", "결제 이벤트 전송 점검 (Phase 6c)"). 모두 0이 된 뒤부터 이전 버전을 모두 내릴 때까지는 재시도하지 않는다.

   ```sql
   SELECT (SELECT COUNT(*) FROM payment_lab.payment_attempt WHERE status IN ('SENDING', 'UNKNOWN')) AS attempts,
          (SELECT COUNT(*) FROM payment_lab.recovery_task WHERE state IN ('PENDING', 'PARKED')) AS tasks,
          (SELECT COUNT(*) FROM payment_lab.outbox_event WHERE state <> 'SENT') AS events;
   ```

3. 새 버전을 모두 내리고, 이전 버전을 `--payment.recovery.enabled=false`로 띄운다. 2를 기다리지 못했다면 이것이 이벤트 없는 확정을 막는 유일한 방법이다.
4. 이전 버전이 떠 있는 동안에도 결제와 취소는 막아 둔다. 그동안 받은 결제는 아래 1, 받은 취소는 아래 3이 된다.
5. 이전 버전을 모두 내리고 새 버전을 띄운다. 요청은 아직 막아 둔다.
6. **2의 세 수를 다시 본다.** 2를 건너뛰었다면 격리된 이벤트나 미확정 작업이 남아 있을 수 있고, 아래의 대조 SQL은 이벤트가 있는지만 볼 뿐 보내졌는지는 보지 않는다. 0이 아니면 2와 같이 정리한다.
7. 아래 SQL로 세 경우를 찾는다. 모두 0행이면 요청을 다시 받는다. 행이 있으면 표를 보고 그 결제를 따로 처리할 사람을 정한 뒤 받는다.

아래 SQL은 `paymentlab` 계정으로 실행할 수 있다.

```sql
-- 1. 이전 버전이 시작한 결제: 주문은 등록됐는데 결제에 등록 식별자가 없다
SELECT p.id AS payment_id, p.channel, p.order_ref, p.status
FROM payment_lab.payment p
JOIN payment_lab.orders po ON po.channel = p.channel AND po.order_ref = p.order_ref
WHERE po.registration_id IS NOT NULL AND p.order_registration_id IS NULL AND p.status <> 'FAILED';

-- 2. 승인을 이전 버전이 확정한 결제: 완료인데 PAYMENT_PAID 이벤트가 없다
SELECT p.id AS payment_id, p.channel, p.order_ref, p.status
FROM payment_lab.payment p
WHERE p.order_registration_id IS NOT NULL AND p.status IN ('PAID', 'CANCELING', 'CANCELED')
  AND NOT EXISTS (SELECT 1 FROM payment_lab.outbox_event e
                  WHERE e.payment_id = p.id AND e.event_type = 'PAYMENT_PAID');

-- 3. 이전 버전이 끝낸 취소: 완료된 취소인데 이벤트가 없다
SELECT c.id AS cancel_id, c.payment_id, p.channel, p.order_ref
FROM payment_lab.payment_cancel c
JOIN payment_lab.payment p ON p.id = c.payment_id
WHERE p.order_registration_id IS NOT NULL AND c.status = 'COMPLETED'
  AND NOT EXISTS (SELECT 1 FROM payment_lab.outbox_event e WHERE e.cancel_id = c.id);
```

| 경우 | 남는 상태(6b jar로 한 번 확인) |
|---|---|
| 1 | 주문이 `PAYMENT_PENDING`으로 남는다 |
| 2, 카드 몫이 있는 취소 | 주문이 `PAYMENT_PENDING`으로 남는다. 새 버전에서 취소하면 순번 CHECK(`chk_outbox_event_sequence`)에 걸려 **확정이 롤백된다.** 응답은 202 `CANCELING`이고, 조회 작업도 3번 실패해 `PARKED`(`APPLY_ROLLBACK`)가 된다. 결제사에 취소 요청은 이미 나간 뒤다 |
| 2, 카드 몫이 0원인 취소 | 결제사를 부르지 않고 한 트랜잭션에서 끝내므로 취소 전체가 롤백된다. 응답은 오류이고 결제는 `PAID` 그대로다. 결제사 기록도 복구 작업도 없다(자동 테스트로 확인) |
| 3 | 주문의 취소액이 결제보다 적다. 그 결제를 새 버전에서 더 취소하면 그 이벤트는 422로 격리된다 |

빠진 이벤트를 만들어 넣는 기능은 없다. 찾은 주문은 결제 원장과 대조해 따로 처리해야 하며, 그 절차는 만들지 않았다. 2번의 결제는 새 버전에서 취소하지 않는다.

## 결제사 승인 기록 보존 전제

`WINDOWED` 시도의 확정 미처리 판정(NOT_FOUND_FINAL → FAILED)은 **결제사(Mock) 승인 기록이 끊김 없이 보존된다**는 전제 위에 있다. Mock DB(`mockpg`)가 유실되거나 승인 이전 시점으로 복원되면, 기한이 지난 조회가 실제로 있던 승인을 찾지 못하고 `NOT_PROCESSED`를 **저장**한 뒤 NOT_FOUND_FINAL을 돌려준다. 앱은 이를 FAILED로 확정하고 같은 주문의 재결제를 허용하므로 이중 승인이 될 수 있다. 조회 자체가 판정을 저장하므로 한 번 잘못 저장된 판정은 이후 조회와 승인 요청에도 그대로 쓰인다. 빈 DB 자동 생성(`createDatabaseIfNotExist`, Mock Flyway)은 최초 기동 편의 기능일 뿐 기록 복구를 보장하지 않는다.

취소도 같은 전제 위에 있다. 결제사가 취소를 저장한 뒤 응답이 유실돼 앱에 CANCELING이 남았는데 Mock DB가 그 이전 시점으로 복원되면(다른 취소 성공 기록도 사라지면), 기한이 지난 취소 조회가 `NOT_PROCESSED`를 저장하고 NOT_FOUND_FINAL을 돌려준다. 앱은 이를 NOT_SENT로 확정하고 결제를 PAID로 되돌린다.

Mock DB 유실이나 복원 시점 불일치가 의심되면:

1. 복구 작업자를 멈추고(`payment.recovery.enabled=false`로 재기동) 신규 결제·취소 요청을 차단하며, 운영자 재시도(`/retry`)도 하지 않는다. 기한이 지난 뒤의 조회는 그 자체로 판정을 저장하므로, 작업자가 돌거나 재시도가 조회를 예약하면 잘못된 `NOT_PROCESSED`가 계속 저장된다.
2. 결제사 측 승인·취소 원장(실제 결제사라면 정산·거래 조회 자료)과 앱의 AUTHORIZE·CANCEL 시도를 함께 대조한다. 미확정 건(`payment_attempt.status IN ('SENDING','UNKNOWN')`)과 작업(`recovery_task.state IN ('PENDING','PARKED')`)을 모두 점검한다. 격리된 작업도 미확정 거래일 수 있다.
3. 복원 영향 기간에 이미 FAILED로 확정된 승인과 NOT_SENT로 확정된 취소도 확인한다. 미확정 작업만 조회하면 이미 닫힌 건을 찾을 수 없다.
4. 기록의 일관성을 확인한 뒤 작업자와 결제·취소 유입을 재개한다. 잘못 확정된 건의 정정은 아직 없고 Phase 4 대사로 이월했다(decisions.md "Phase 2b 취소 결정").

## 복구 작업 점검

### 결제사별 루프, 정찰, 앞당기기

- **루프.** 설정된 결제사마다 복구 루프 하나가 전용 스레드(로그의 스레드 이름 `recovery-A`, `recovery-B`)에서 돈다. 자기 결제사의 작업만 처리하므로, 답하지 않는 결제사가 다른 결제사의 복구를 막지 않는다. 결제사 하나에 대한 호출은 인스턴스마다 한 번에 하나다.
- **결제사 상태.** 루프는 결제사를 "의심" 또는 "살아남"으로 기억한다(인스턴스 메모리). 앱이 뜨면 의심이고, 조회가 `NO_RESPONSE`로 끝나도 의심이다. 결제사가 유효한 답을 주거나 그 결제사의 회로가 `HALF_OPEN`에서 `CLOSED`가 되면 살아남이다.
- **정찰.** 의심 상태이고 실행할 시각이 된 작업이 없으면, `probe-interval`(30초)마다 `NO_RESPONSE`로 기다리는 조회 작업 하나를 먼저 조회한다(마지막 확인이 가장 오래된 것). 또 답이 없으면 그 작업의 횟수와 다음 시각은 그대로다. 정찰만의 로그는 없고, 보통 조회와 같은 `결제사 조회 실패`·`결제사 조회 응답` 로그가 남는다. 보상 취소 전송은 정찰하지 않는다.
- **앞당기기.** 결제사가 살아나면 `NO_RESPONSE`로 기다리던 조회의 다음 시각을 지금으로 당긴다. 로그는 `밀린 복구 조회를 앞당겼습니다: provider=..., count=...` (INFO)다. 당기는 것은 조회 시각뿐이며 승인을 다시 보내지 않는다. 당기다 실패하면 `밀린 복구 조회를 앞당기지 못했습니다` (ERROR)가 남는다. 하나도 당기지 못했으면 다음 실행에서, 100건씩 나눈 묶음의 일부를 당긴 뒤였으면 `probe-interval`(30초) 뒤에 남은 것을 다시 확인한다.
- **답이 온 뒤의 간격.** `NO_RESPONSE` 뒤에 "기록 없음"이나 "처리 중"을 받으면 간격을 15초부터 다시 센다.

선점 실패와 반영 실패는 로그로 구분한다.

- **선점 실패**: `복구 작업 선점 실패, 이번 실행을 마칩니다: provider=...` (ERROR). 선점 트랜잭션이 롤백돼 lease·`alerted_at`이 기록되지 않고 그 결제사의 실행이 끝난다. 원인이 특정 행(예: 변환할 수 없는 값)이면 다음 폴링에서도 같은 행에서 실패하므로, **그 결제사의** 뒤 작업과 30분 알림이 함께 밀린다. 다른 결제사의 루프는 계속 돈다. DB 전체 장애라면 모든 루프가 실패하며, 각 루프는 이전 실행이 끝난 뒤 폴링 간격(기본 1초)마다 한 번씩만 다시 시도한다.
- **반영 실패**: 선점은 커밋된 뒤라 그 작업만 다루고 같은 실행의 다른 작업은 계속 처리된다. 실패는 별도 트랜잭션에서 기록해 재예약하거나 격리한다. 로그로 구분한다.

| 상황 | 로그 | 후속 처리 |
|---|---|---|
| 조회 중 앱 예외 | `복구 조회 실패: taskId=..., attemptId=...` (ERROR) | `INQUIRY_EXCEPTION` 기록 후 재예약 또는 격리 |
| 반영 트랜잭션 롤백 | `복구 반영 실패: taskId=..., attemptId=...` (ERROR) | `APPLY_ROLLBACK` 기록 후 재예약 또는 격리 |
| 실패 기록기까지 실패 | `복구 실패 기록 실패` (ERROR) | 기록이 없으므로 lease 만료 뒤 다시 선점 |
| 연속 실패가 상한에 도달 | `복구 작업을 격리했습니다: taskId=..., taskType=..., paymentId=..., attemptId=..., lastFailure=...` (WARN) | PARKED로 바뀌어 자동 선점이 멈춘다. 원인을 확인한 뒤 작업 유형·상태에 따라 대응한다. 보상 취소 전송 작업은 재시도할 수 없다(아래 "격리(PARKED) 작업 점검 절차") |

운영 재시도가 성공해도 조회가 예약된 것뿐이다. 이후 작업 상태(DONE 여부)와 결제 결과를 다시 확인한다(아래 "운영 API").

선점 실패 로그가 연속으로 나오면 기한이 지난 PENDING 작업의 적체를 결제사별로 함께 확인한다.

```sql
SELECT a.provider, COUNT(*) AS overdue, MIN(t.next_run_at) AS oldest
FROM recovery_task t
JOIN payment_attempt a ON a.id = t.attempt_id
WHERE t.state = 'PENDING' AND t.next_run_at <= UTC_TIMESTAMP(6)
GROUP BY a.provider;
```

한 결제사의 `oldest`가 계속 같고 `overdue`가 늘면서 선점 실패 로그도 이어지면, 그 결제사의 선점이 첫 행에서 막혔을 가능성이 크다. 로그가 없으면 처리량이나 결제사 지연을 본다.

**위 SQL이 0건인데 선점 실패가 이어지면 먼저 로그의 예외 이름과 DB 상태를 본다.** 후보를 읽거나 트랜잭션을 여는 단계의 DB 오류라면 적체와 상관없이 난다. DB가 정상이면 정찰용 선점이 특정 행에서 실패하는 것일 수 있다. 두 선점은 같은 로그와 지표를 쓰고, 정찰은 실행 시각이 아직 오지 않은 작업을 마지막 확인이 오래된 순서로 고르므로 위 SQL에 나오지 않는다. 이때는 아래 결과의 첫 행부터 확인한다.

```sql
SELECT t.id, t.attempt_id, t.task_type, t.next_run_at, t.updated_at
FROM recovery_task t
JOIN payment_attempt a ON a.id = t.attempt_id
WHERE a.provider = 'A' -- 알림의 provider 라벨
  AND t.state = 'PENDING' AND t.last_outcome = 'NO_RESPONSE' AND t.apply_failure_count = 0
  AND t.task_type IN ('INQUIRE_AUTHORIZATION', 'INQUIRE_CANCELLATION')
  AND t.next_run_at > UTC_TIMESTAMP(6)
  AND (t.lease_until IS NULL OR t.lease_until < UTC_TIMESTAMP(6))
ORDER BY t.updated_at, t.id
LIMIT 10;
```

반영 실패로 격리된 작업은 아래 "운영 API"로 다룬다.

연속 선점 실패는 결제사별(`provider` 라벨) 지표 `payment.recovery.claim.consecutive.failures`, 적체는 `payment.recovery.overdue`와 `payment.recovery.overdue.age.max`로도 본다(아래 "지표와 알림 (Phase 5b)"). 적체 지표에는 결제사 라벨이 없다. 지표는 막혔다는 것까지만 알린다. 보통 선점이 어느 행에서 막혔는지는 적체 SQL의 조건에 그 결제사를 더해 `next_run_at`이 가장 이른 작업부터 확인한다(정찰용 선점은 위의 정찰 후보 SQL).

## 지표와 알림 (Phase 5b)

앱은 관리 포트에 Prometheus 형식의 지표를 내고, compose의 `monitoring` 프로파일이 Prometheus(수집·알림 규칙)와 Grafana(대시보드)를 띄운다. **알림은 외부로 보내지 않는다.** Grafana와 Prometheus 화면을 봐야 알 수 있고, Prometheus가 꺼져 있으면 아무것도 알리지 않는다.

### 실행

"로컬 실행"의 3번에서 프로파일을 함께 준다. 앱 기동(4번)은 그대로다. 프로파일 없이 `docker compose up -d --build`를 쓰면 MySQL, Mock, 주문 서비스만 뜬다. 비밀값을 `export`한 셸에서 실행한다.

```bash
docker compose --profile monitoring up -d --build
```

```bash
# 앱의 지표(관리 포트. 같은 호스트에서만 닿는다)
curl -s http://127.0.0.1:8081/actuator/prometheus
curl -s http://127.0.0.1:8081/actuator/health

# Prometheus의 수집 대상, 알림 규칙, 지금 켜진 알림
curl -s http://127.0.0.1:9090/api/v1/targets
curl -s http://127.0.0.1:9090/api/v1/rules
curl -s http://127.0.0.1:9090/api/v1/alerts
```

| 화면 | 주소 |
|---|---|
| Grafana 대시보드(로그인 없이 보기 권한. 로그인 폼과 Basic 인증은 껐다) | http://127.0.0.1:3000/d/payment-lab |
| Prometheus | http://127.0.0.1:9090 |

종료할 때도 프로파일을 함께 준다. 프로파일 없이 `docker compose down`을 하면 Prometheus와 Grafana 컨테이너가 남는다.

```bash
docker compose --profile monitoring down        # 데이터까지 지우려면 -v
```

설정, 알림 규칙, 대시보드는 `monitoring/` 아래에 있고 읽기 전용으로 마운트한다. 수집 간격은 15초다. Prometheus와 Grafana의 데이터에는 볼륨을 두지 않았다.

### 관리 포트와 주소

관리 포트는 `127.0.0.1:8081`이다. 환경 변수 `MANAGEMENT_SERVER_PORT`, `MANAGEMENT_SERVER_ADDRESS`로 바꾼다(포트를 바꾸면 `monitoring/prometheus/prometheus.yml`의 대상도 바꾼다). **지표 경로에는 인증이 없다.** 같은 호스트에서만 닿는 것이 유일한 경계이므로, 주소를 넓히면 방화벽 등 네트워크에서 8081을 막아야 한다.

Docker Desktop(macOS에서 확인)의 컨테이너는 `host.docker.internal`로 호스트의 `127.0.0.1:8081`에 닿는다. **리눅스의 Docker Engine에서는 닿지 않는다.** `MANAGEMENT_SERVER_ADDRESS`를 컨테이너에서 닿는 주소(Docker 브리지 주소 등)로 바꾸고, `prometheus` 서비스에 `extra_hosts: ["host.docker.internal:host-gateway"]`를 더해야 한다. 리눅스에서는 실행해 확인하지 않았다.

### 지표

이름은 Micrometer 표기다. Prometheus에서는 `.`이 `_`로 바뀌고, 카운터에는 `_total`, 타이머에는 `_seconds`(`_bucket`·`_count`·`_sum`)가 붙는다. 단위가 있는 값은 이름 끝에 단위도 붙는다. 예를 들어 `payment.attempt.results`는 `payment_attempt_results_total`, `payment.gateway.calls`는 `payment_gateway_calls_seconds_count`, `payment.recovery.overdue.age.max`는 `payment_recovery_overdue_age_max_seconds`, `mysql.row.lock.time`은 `mysql_row_lock_time_milliseconds_total`이다.

| 항목 | 지표 | 태그 |
|---|---|---|
| 승인/거절/미확정/미전송(결제사·채널·단계) | `payment.attempt.results` | `provider`, `channel`, `operation`, `phase`, `result`, `reason` |
| 응답시간 p50/p95/p99 | `http.server.requests`, `payment.gateway.calls` | |
| 결제사 호출(실제로 나간 HTTP만) | `payment.gateway.calls` | `provider`, `operation`, `outcome`, `reason` |
| 결제사·채널별 지연 | `payment.attempt.call` | `provider`, `channel`, `operation` |
| 외부 API 타임아웃 | `payment.gateway.calls`의 `reason="RESPONSE_TIMEOUT"` | |
| 회로와 Bulkhead | `payment.gateway.circuit.state`, `payment.gateway.circuit.transitions`, `payment.gateway.bulkhead.available`, `payment.gateway.bulkhead.online.available` | `provider`, `state` 또는 `to` |
| DB 풀 | `hikaricp.connections.*` | `pool` |
| 행 잠금 대기(**MySQL 서버 전체**) | `mysql.row.lock.waits`, `mysql.row.lock.time`, `mysql.row.lock.current.waits` | |
| 복구 작업 수와 적체 | `payment.recovery.tasks`, `payment.recovery.overdue`, `payment.recovery.overdue.age.max` | `task_type`(`tasks`는 `state`도) |
| 미확정의 나이, 30분 초과 | `payment.recovery.unresolved.age.max`, `payment.recovery.unresolved.long` | `task_type` |
| 선점 실패 | `payment.recovery.claim.failures`, `payment.recovery.claim.consecutive.failures` | `provider` |
| 복구 소요 | `payment.recovery.duration` | `provider`, `operation` |
| 매입 지연, 미입금, 차이 금액 | `settlement.issues`, `settlement.issue.difference` | `issue_type`, `provider`(`issues`는 `handling`, `status`도) |
| 이슈 평균 처리시간(최근 30일) | `settlement.issue.resolution.avg`, `settlement.issue.resolution.count` | `issue_type`, `status` |
| 스케줄 막힘·`EXPIRED`·누락 | `settlement.schedule.days`, `settlement.schedule.expired.recent`, `settlement.schedule.open.age.max`, `settlement.schedule.missing.days`, `settlement.close.prepared.age` | `days`만 `status` |
| 대사 상태 | `settlement.reconcile.latest`, `settlement.reconcile.last.success` | `latest`만 `status` |
| 포인트 잔액·예약 적체 | `point.balance`, `point.reserved`, `point.reservations.held`, `point.reservations.held.age.max` | |
| 상태 집계가 멈췄는지 | `payment.metrics.snapshot.last.success` | `group` |
| 보내지 못한 결제 이벤트(전송을 켠 앱만) | `payment.outbox.events`, `payment.outbox.oldest.pending.age` | `events`만 `state`(`PENDING`, `PARKED`) |
| 결제 이벤트 전송 결과(전송을 켠 앱만) | `payment.outbox.sends` | `result`(`SENT`, `PARKED`, `RETRY`) |

- **사건**(시도 결과, 호출 타이머, HTTP, 회로 전이, 선점 실패 누계)은 앱이 난 순간에 센다. 시도 결과는 트랜잭션이 커밋된 뒤에 세며, 커밋과 기록 사이에 프로세스가 죽으면 그 건은 빠진다. 재시작하면 0부터다.
- **상태**(복구, 정산, 포인트, 행 잠금)는 앱이 주기적으로 DB를 읽어 갱신한다(복구·행 잠금 15초, 정산·포인트 1분. 설정 `payment.metrics.snapshot.*`). 조회가 실패하면 마지막 값을 그대로 둔다.
- 정산 이슈 지표는 대사가 커밋한 이슈 행의 집계다. 대사를 돌리지 않거나 도중에 실패하면 실제보다 늦으므로 `settlement.reconcile.latest`를 함께 본다.
- 평균 처리시간은 `resolved_at - opened_at`이다. 끝난 이슈가 없으면 그 시계열이 없어 패널에 "데이터 없음"이 보인다.
- 앱이 내려가면 대시보드의 값 하나를 보이는 패널은 "No data" 또는 "데이터 없음"이 된다("앱 상태"는 `DOWN`, "켜진 알림 수"는 켜진 알림 수). 그래프 패널은 앞서 수집한 구간을 계속 그린다.

### 정확한 건수

지표는 추이용이다. 정확한 건수는 원장 DB에서 센다.

```sql
-- 카운터는 추이용이다. 정확한 건수는 원장에서 센다
SELECT provider, operation, status, COUNT(*) FROM payment_attempt GROUP BY provider, operation, status;
```

### 알림 대응

규칙 파일은 `monitoring/prometheus/rules/payment-lab.rules.yml`이다. 수치의 근거는 둘로 나뉜다.

- **실측과 대조한 여섯 개**(`RecoveryStuck`, `RecoveryClaimFailing`, `CircuitOpened`, `AuthorizationFailureRatioHigh`, `PaymentApiSlow`, `ConnectionPoolExhausted`): Phase 5d에서 대조했고 수치를 바꾸지 않았다. 측정에서 켜지는 것까지 본 것은 `CircuitOpened`, `AuthorizationFailureRatioHigh`, `ConnectionPoolExhausted`(Phase 6a의 온라인 초당 300건)이고, 나머지는 켜지지 않는 것만 확인했다. `RecoveryStuck`은 5분 장애에서 식의 최댓값이 58.0초로 기준 60초와 2초 차이였다([측정 결과](performance/phase5d-payment-load-recovery.md)의 "알림 대조").
- **나머지**: 실측하지 않았다. 규칙(30분 미확정, 정산의 시간 규칙, 집계·수집 간격)에서 나온 값이다.

| 알림(등급) | 뜻 | 먼저 볼 것 |
|---|---|---|
| `UnresolvedOver30Minutes`(critical) | 30분 넘게 미확정인 결제 시도가 있다 | 앱 로그의 30분 초과 WARN(어느 결제인지. 30분이 되기 전에 `PARKED`된 작업은 더는 선점되지 않아 이 WARN이 없을 수 있으므로 격리된 작업도 본다), 결제사 호출 실패 사유 패널, "복구 작업 점검"과 "격리(PARKED) 작업 점검 절차" |
| `RecoveryStuck`(critical) | 실행 시각이 지난 복구 작업이 60초 넘게 밀린 상태가 2분 이어진다 | "복구 작업 점검"의 선점 실패 로그와 결제사별 적체 SQL. 선점 실패가 없으면 처리량(작업 수와 결제사 지연). `CircuitOpened`가 함께 켜졌으면 표 아래 설명 |
| `RecoveryClaimFailing`(critical) | 한 인스턴스에서 한 결제사의 선점이 연속 3번 이상 실패한 상태가 1분 이어진다 | 알림의 `provider` 라벨, 앱 로그 `복구 작업 선점 실패`, DB 상태, "복구 작업 점검" |
| `RecoveryTaskParked`(warning) | 격리된 복구 작업이 있다 | "격리(PARKED) 작업 점검 절차" |
| `CircuitOpened`(warning) | 최근 5분에 회로가 열렸거나 지금 `OPEN`·`FORCED_OPEN`이다 | 타임아웃·실패 사유 패널, 결제사 상태, "Circuit Breaker와 Bulkhead" |
| `AuthorizationFailureRatioHigh`(warning) | 결제사별로, 5분에 최초 승인 시도가 20건 이상이고 미확정+미전송이 20%를 넘는다(거절은 세지 않는다. 건수는 Prometheus가 어림한 증가량이라 한두 건 차이가 날 수 있다) | 최초 결과 비율과 장애 비율 패널, 결과·사유별 건수(표 아래 쿼리), 결제사 호출 실패 사유 |
| `PaymentApiSlow`(warning) | `POST /v1/payments`의 p95가 500ms를 넘는 상태가 5분 이어진다 | 호출 지연 p95(결제사·작업), 커넥션 획득 p95, 행 잠금 대기. 결제사 호출 구간이 느리면 결제사 상태, 네트워크, 앱의 HTTP 클라이언트를 함께 본다(호출 시간에는 HTTP 클라이언트 처리와 응답 본문 읽기도 들어간다) |
| `ConnectionPoolExhausted`(warning) | DB 커넥션을 기다리는 요청이 1분 이어진다 | 커넥션 사용·대기, 행 잠금 대기, MySQL의 긴 트랜잭션 |
| `ScheduleDayExpired`(critical) | 최근 3일 안에 `EXPIRED`가 된 정산 영업일이 있다 | "`EXPIRED`가 된 영업일" |
| `ScheduleDayStuck`(warning) | `OPEN` 영업일이 끝난 지 48시간이 넘었다 | "멈춘 까닭 보기" |
| `ScheduleDayMissing`(critical) | 열렸어야 할 영업일 행이 없는 상태가 30분 이어진다(스케줄이 켜진 경우) | "일별 체인 스케줄", `PREPARED`로 남은 회차("중단된 마감") |
| `SettlementCloseStuck`(critical) | 마감 회차가 1시간 넘게 `PREPARED`다 | "중단된 마감" |
| `DepositOverdue`(warning) | `NOT_DEPOSITED`·`DEPOSIT_SHORT`의 `OPEN` 이슈가 있다 | "입금 단계 이슈와 대응" |
| `MetricsSnapshotStale`(warning) | 상태 집계가 5분 넘게 갱신되지 않았거나, 한 번도 성공하지 못한 채 1분이 지났다. 그 묶음의 값과 알림은 믿을 수 없다 | 알림의 `group` 라벨, 앱 로그의 집계 실패, DB 상태 |
| `OutboxStuck`(critical) | 가장 오래 기다린 결제 이벤트가 5분을 넘은 상태가 1분 이어진다 | "결제 이벤트 전송 점검 (Phase 6c)" |
| `OutboxParked`(warning) | 격리된 결제 이벤트가 있다 | "결제 이벤트 전송 점검 (Phase 6c)" |
| `AppDown`(critical) | Prometheus가 1분 넘게 앱의 지표를 수집하지 못한다. 이 동안 상태 지표와 그 알림은 사라진다 | 앱 프로세스와 로그, 관리 포트의 주소·포트 설정(리눅스면 위 "관리 포트와 주소") |

**`RecoveryStuck`과 `CircuitOpened`가 함께 켜진 경우.** 결제사가 오래 답하지 않아, 5분 간격으로 돌아오는 그 결제사의 작업이 조회 속도보다 많아졌을 수 있다(응답 없는 조회는 10건에 약 21초다). 완전한 장애가 20분쯤 이어지면 작업이 약 140건을 넘어 생긴다(계산이며 재지 않았다). 이때는 먼저 `CircuitOpened`의 `provider` 라벨로 결제사 상태를 확인하고, 결제사별 적체 SQL에서 그 결제사의 적체인지 본다. 결제사가 살아나면 루프가 밀린 조회를 당겨 처리한다. 다른 결제사의 적체이거나 선점 실패 로그가 있으면 앱·DB 문제를 따로 본다.

`AuthorizationFailureRatioHigh`의 내역은 Prometheus 화면에서 다음 쿼리로 본다. `NOT_SENT`는 `reason`(`CIRCUIT_OPEN`, `BULKHEAD_FULL`, `CONNECT_FAILED`)으로 나뉘고, `UNKNOWN`의 `reason`은 `NONE`이므로 까닭은 결제사 호출 실패 사유에서 본다.

```promql
sum by (provider, result, reason) (increase(payment_attempt_results_total{operation="AUTHORIZE",phase="INITIAL",result=~"UNKNOWN|NOT_SENT"}[5m]))
```

알려진 한계는 [docs/spec/decisions.md](spec/decisions.md)의 "Phase 5b 지표 결정"에 있다.

## 운영 API

복구 작업 조회와 재시도, 결제 이벤트 재전송(아래 "결제 이벤트 전송 점검 (Phase 6c)") 등에 쓰는 API다. 모든 요청에 `X-Ops-Token`(`payment.ops.token`과 같은 값)과 `X-Operator-Id`(1~64자, 영숫자·`-`·`_`) 헤더가 정확히 한 번씩 있어야 하며, 없거나 틀리면 401이다. 존재하지 않는 `/v1/ops/**` 경로도 인증이 먼저라서 토큰이 없으면 401, 유효한 토큰이면 404다. 토큰은 환경 변수 `PAYMENT_OPS_TOKEN`으로만 주입한다. **토큰이 비어 있으면 운영 API 전체가 401이라 사실상 꺼진다**(설정 누락 시 열리지 않는다).

```bash
export PAYMENT_OPS_TOKEN='<충분히 긴 임의 문자열>'   # 앱 기동 전에 설정한다

# 격리(PARKED)된 취소 조회 작업 목록. state, type, outcome, from, to, page, size 지원
curl -s 'http://localhost:8080/v1/ops/recovery-tasks?state=PARKED&type=INQUIRE_CANCELLATION' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 작업 재시도
curl -s -X POST http://localhost:8080/v1/ops/recovery-tasks/17/retry \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

목록 조회 입력 규칙은 다음과 같다.

- `from`/`to`는 UTC ISO-8601이며 `from` 이상 `to` 미만이다. 마이크로초보다 정밀한 값은 마이크로초로 올림해 비교한다(저장 정밀도가 마이크로초라 결과는 원본 경계와 같다).
- 허용 범위는 `1000-01-01T00:00:00Z` ~ `9999-12-31T23:59:59.999999Z`(올림 후 기준)이고, 밖이면 400 `INVALID_REQUEST`다. `from`이 `to`보다 뒤여도 400이다.
- `state`/`outcome`을 생략하면 필터 없음이고, 빈 값(`state=`)으로 보내면 400이다.

재시도는 결제사 **조회만 다시 예약**한다. 승인이나 취소를 다시 보내지 않고 운영자가 결과를 정하지도 않는다. 응답은 PARKED·PENDING(유효한 lease 없음) 200, 유효한 lease가 있으면 409 `TASK_IN_PROGRESS`, DONE이면 409 `TASK_DONE`, 없는 작업은 404다. 다만 보상 취소 전송 작업(`SEND_COMPENSATION_CANCEL`)과 Attempt가 이미 종료된(SENDING·UNKNOWN이 아닌) 작업은 PARKED·PENDING이어도 409 `OPS_RETRY_NOT_ALLOWED`다(DONE·lease 판정이 먼저다). 앞의 것은 재시도하면 카드 취소를 다시 보내게 되고, 뒤의 것은 재시도해도 버려지기 때문이다. 작업을 바꾼 요청은 `ops_audit_log`에 운영자 ID와 전후 상태를 한 행으로 남긴다.

### 격리(PARKED) 작업 점검 절차

반영 트랜잭션이 3회 연속 실패한 작업은 PARKED로 격리돼 더는 자동으로 처리되지 않는다. 결제 상태는 격리 시점 그대로 남는다(취소는 CANCELING, 보상 취소는 RECOVERING). 보상 취소의 거절·시도 상한도 작업을 PARKED로 둔다(아래 "보상 취소").

1. 목록 조회: `GET /v1/ops/recovery-tasks?state=PARKED`로 격리 작업을 찾는다.
2. 원인 확인: 응답의 `lastFailure`(`APPLY_ROLLBACK`, `INQUIRY_EXCEPTION`, `ATTEMPT_RESOLVED` 등)와 격리 시점의 WARN 로그(taskId, paymentId, attemptId, lastFailure)를 본다. 원장 유일 제약 위반 같은 롤백 원인은 앱 로그의 `constraint=` 요약에 나온다.
3. 대상 구분: 응답의 `taskType`, 결제 상태(`SELECT status FROM payment WHERE id = <paymentId>`), Attempt 상태(`SELECT status FROM payment_attempt WHERE id = <attemptId>`)를 먼저 확인한다.

   | 대상 | 대응 |
   |---|---|
   | 보상 취소 전송 작업(`SEND_COMPENSATION_CANCEL`) | 재시도할 수 없다(409). 아래 "보상 취소" 절차를 따른다 |
   | 결제가 `RECOVERING`인 `INQUIRE_CANCELLATION`, Attempt가 종료 상태 | 보상 취소의 거절·시도 상한 등이다. 재시도할 수 없다(409). 아래 "보상 취소" 절차를 따른다 |
   | 그 밖의 조회 작업(승인·고객 취소·보상 취소 조회), Attempt가 SENDING·UNKNOWN | 4·5번대로 원인을 없애고 재시도한다 |
   | 일반 승인·고객 취소 조회 작업, Attempt가 종료 상태 | 조회할 것이 없어 재시도할 수 없다(409). 결제·Leg·Attempt·원장 상태가 서로 맞는지 데이터 정합성 문제로 대조한다. 보상 취소의 수기 환불 절차 대상이 아니다 |

4. 원인 제거: 코드나 데이터 결함을 고친다. 원인이 남아 있으면 재시도해도 다시 3회 실패하고 격리된다.
5. 재시도: `POST /v1/ops/recovery-tasks/{id}/retry`를 호출하면 작업자가 다음 실행에서 조회해 확정한다.

### CONFLICT 건의 운영자 대조

결제사의 **남은 금액**(승인 금액 − 성공한 취소의 합)이 앱이 아는 것과 다르면 취소 조회가 `CONFLICT`를 돌려준다. 두 가지다. 남은 금액보다 큰 취소를 보내 결제사가 409 `ALREADY_CANCELED`로 기록한 요청, 또는 결제사에 기록이 없고 유효 기한(5분)이 지났는데 남은 금액이 0인 요청이다. 앞선 부분 취소가 있어도 남은 금액이 있으면 충돌이 아니라 `NOT_FOUND_FINAL`(미처리 확정)이다. 앱은 확정하지 않고 결제를 CANCELING으로 유지하며(`last_outcome = CANCEL_CONFLICT`, 격리하지 않고 계속 조회) 상태에 들어올 때 `취소 조회 충돌` WARN을 한 번 남긴다. 앱과 결제사 기록이 어긋난 것이라 자동으로 풀 수 없고 재시도로도 풀리지 않는다.

1. WARN 로그의 paymentId로 결제와 취소 Attempt를 확인한다(`last_outcome = CANCEL_CONFLICT`, 결제 CANCELING).
2. 결제사 측 원장(실제 결제사라면 거래·정산 조회)에서 원거래의 취소 기록과 그 취소 요청의 출처를 확인한다.
3. 어긋난 원인을 정리한다. 이 단계의 자동 정정 기능은 없다(Phase 4 대사로 이월).

## 포인트 이상 예약 대조

"POINT Leg는 FAILED인데 예약이 HELD"인 행은 이상 예약이다. 데이터 불일치 때문에 보상 취소로 갔거나, 카드 실패를 반영할 때 예약을 안전하게 해제할 수 없었던 경우다. 자동으로 풀지 않는다. 아래 읽기 전용 SQL로 **후보**를 찾는다. 원인에 예약 금액 불일치, 배분 합계 불일치, `reserved` 부족이 포함되므로 조회된 예약의 `amount`만큼 계정·Lot의 `reserved`가 묶여 있다고 볼 수 없다.

```sql
SELECT r.id AS reservation_id, r.member_id, l.payment_id, p.status
FROM point_reservation r
JOIN payment_leg l ON l.id = r.leg_id
JOIN payment p ON p.id = l.payment_id
WHERE r.status = 'HELD' AND l.status = 'FAILED';
```

1. 앱 로그에서 `보상 취소를 시작합니다` 또는 `이상 예약으로 남깁니다` WARN의 사유를 확인한다.
2. 결제사 측 승인·취소 원장과 앱의 `payment`·`payment_entry`·`point_ledger`를 대조하고, `point_account.reserved`, 배분 Lot의 `point_lot.reserved`, `point_reservation.amount`, `point_reservation_lot.amount`가 서로 맞는지 확인한다. `status`가 `RECOVERING`이면 보상 취소가 아직 끝나지 않은 것이다(아래 "보상 취소").
3. 결과를 Phase 4 정정 대상으로 기록한다. **예약·계정·Lot·원장을 손으로 고치지 않는다.**

같은 조건은 정산 대사(`RECONCILE`)에서도 `ORPHAN_POINT_RESERVATION` 이슈(`sourceRef`는 `RESERVATION:{예약 ID}`)로 잡힌다. 예약이 HELD가 아니게 되면 다음 대사에서 `RESOLVED`가 된다(아래 "정산 대사").

위 SQL은 HELD로 남은 예약만 찾는다. 예약이 없거나 이미 다른 상태라 보상 취소로 간 건은 1의 WARN으로 확인한다.

## 취소 금액 대조

앱 DB 안에서 누적 취소액, 취소 원장, 취소 건, 포인트 복원이 서로 맞는지 보는 읽기 전용 SQL이다. **두 조회 모두 결과가 0행이어야 한다.** 앱과 결제사의 대조는 여기에 없다(아래 "정산 대사"의 승인 대사).

Leg의 누적 취소액과 상태가 취소 원장의 합과 맞는지 본다.

```sql
SELECT g.payment_id, g.id AS leg_id, g.method, g.status, g.amount, g.canceled_amount,
       COALESCE(SUM(e.amount), 0) AS ledger_canceled
FROM payment_leg g
LEFT JOIN payment_entry e ON e.leg_id = g.id AND e.action = 'CANCEL'
GROUP BY g.id
HAVING g.canceled_amount <> ledger_canceled
    OR (g.status = 'CANCELED') <> (g.canceled_amount = g.amount);
```

취소 건마다 원장의 합, 적립분별 복원, 포인트 원장이 몫과 맞는지 본다. 완료(`COMPLETED`)가 아닌 취소 건에는 원장도 복원도 없어야 한다. 보상 취소와 V15 이전의 취소는 취소 건이 없어 첫 번째 조회만 본다.

```sql
SELECT * FROM (
    SELECT c.id AS cancel_id, c.payment_id, c.status, c.card_amount, c.point_amount,
           (SELECT COALESCE(SUM(e.amount), 0) FROM payment_entry e WHERE e.cancel_id = c.id) AS ledger_amount,
           (SELECT COALESCE(SUM(r.amount), 0) FROM point_restore_lot r WHERE r.cancel_id = c.id) AS restore_lot_amount,
           (SELECT COALESCE(SUM(g.delta), 0) FROM point_ledger g
             WHERE g.ref_type = 'PAYMENT_CANCEL' AND g.ref_id = CAST(c.id AS CHAR) AND g.action = 'RESTORE') AS restore_ledger_amount
    FROM payment_cancel c
) t
WHERE t.ledger_amount <> IF(t.status = 'COMPLETED', t.card_amount + t.point_amount, 0)
   OR t.restore_lot_amount <> IF(t.status = 'COMPLETED', t.point_amount, 0)
   OR t.restore_ledger_amount <> IF(t.status = 'COMPLETED', t.point_amount, 0);
```

어긋난 행이 있으면 자동으로 고치는 기능은 없다. 같은 트랜잭션에서 함께 쓰는 값이라 정상 동작에서는 어긋나지 않으므로, 코드 결함이나 DB 직접 수정을 의심하고 조사한다.

## 보상 취소

카드 승인을 반영할 때 포인트 예약을 확정할 수 없으면(예약·계정·Lot의 불일치) 카드 승인을 기록한 채 결제를 `RECOVERING`으로 두고, 복구 작업자가 카드 취소를 보낸다. 포인트 행은 건드리지 않는다. `RECOVERING`은 비최종 상태라 결제 응답은 202이고, 고객 취소는 409, 같은 주문의 새 결제도 409다. 취소가 확정되면 `FAILED`가 된다.

- 작업 `SEND_COMPENSATION_CANCEL`이 취소를 보낸다. 응답이 미확정이면 `INQUIRE_CANCELLATION` 조회로 넘기며, 이 전환이 커밋된 뒤에는 그 SEND 작업을 다시 선점하지 않는다. 다만 전환 전에 사전 검증을 통과하고 멈춰 있던 작업자가 늦게 재개하면 같은 `cancelRequestId`의 전송이 한 번 더 나갈 수 있다(결제사에서 멱등이고, 그 결과 반영은 선점 검사에서 버려진다).
- **같은 Attempt의 재전송**: 전송 결과 반영이나 조회 작업 생성이 롤백되거나, 작업자가 전송 뒤 반영 전에 멈춰 lease가 만료되면 SEND 작업이 남아 **같은 `cancelRequestId`**로 다시 보낸다. 결제사에서 멱등이라 호출이 2회 이상이어도 실제 취소는 최대 1건이다.
- **새 Attempt**: 결제사가 요청을 처리하지 않았음이 확정된 경우(Attempt `NOT_SENT`)에만 새 `cancelRequestId`로 다시 보낸다(5초, 15초 뒤). 상한은 `payment.compensation.max-attempts`(기본 3)다.
- 전송 기록이 여러 건이면 `cancelRequestId`부터 본다. 같은 값이면 한 취소의 재전송이고, 다른 값이면 앞 Attempt가 미처리로 닫힌 뒤의 새 시도다.

자동으로 끝나지 않는 경우는 다음과 같다. 모두 결제는 `RECOVERING`에 남고 운영 재시도는 409 `OPS_RETRY_NOT_ALLOWED`다. 작업 목록은 `state=PARKED`로 조회한다(`outcome=COMPENSATION_REJECTED`·`COMPENSATION_EXHAUSTED`, `type=SEND_COMPENSATION_CANCEL` 필터 가능).

| 구분 | 상태 | 운영자가 할 일 |
|---|---|---|
| `lastOutcome = COMPENSATION_REJECTED` | 결제사가 보상 취소를 거절했다. 카드 승인은 남아 있다 | 결제사 원장을 확인하고 결제사 쪽에서 환불 방법을 정한다. 앱은 다시 보내지 않는다 |
| `lastOutcome = COMPENSATION_EXHAUSTED` | 상한까지 모두 처리되지 않았다. 카드 승인은 남아 있다 | 결제사 연결·상태를 확인하고 결제사 원장과 대조해 수기로 환불한다 |
| `taskType = SEND_COMPENSATION_CANCEL`, `lastFailure`로 격리 | 작업자의 반영이 연속 실패했다. Attempt는 SENDING이고 조회 작업이 없다. `lastFailure` 값과 관계없이 **결제사에는 이미 취소됐을 수 있다**(`APPLY_ROLLBACK`은 전송 뒤 반영이 실패한 것이다) | 결제사 원장에서 취소 여부를 먼저 확인한 뒤 수기 조치한다. 확인 없이 다시 환불하지 않는다 |

앱에서 새 보상 시도를 만들거나 결과를 확정하는 운영 API는 아직 없다(decisions.md "Phase 3 포인트 결정" 이월). 보상 취소 결과를 조회 중일 때(`INQUIRE_CANCELLATION`, Attempt가 SENDING·UNKNOWN)의 재시도와 CONFLICT 대조는 고객 취소와 같다(결제 상태만 `RECOVERING`이다).

## 결제 이벤트 전송 점검 (Phase 6c)

결제 완료와 취소 완료는 확정과 같은 트랜잭션에 `outbox_event`로 저장되고, 전송 작업자가 주문 서비스의 `POST /v1/payment-events`로 보낸다. 상태는 `PENDING`(보낼 것), `SENT`(2xx를 받음), `PARKED`(격리. 사람이 다시 보내야 한다)다. 한 결제의 앞 이벤트가 `SENT`가 아니면 뒤 이벤트는 보내지 않는다.

| 알림 | 뜻 | 먼저 볼 것 |
|---|---|---|
| `OutboxStuck` | 가장 오래된 `PENDING`을 만든 지 5분을 넘은 상태가 1분 이어진다 | 아래 SQL의 `last_result`, 주문 서비스가 떠 있는지 |
| `OutboxParked` | `PARKED`가 1건 이상이다 | 아래 SQL의 `last_result` |

5분은 실측으로 정한 값이 아니다. 두 알림은 전송 주소를 설정한 앱의 지표로만 켜진다.

격리됐거나 밀린 이벤트를 본다. 본문(`payload`)에는 금액이 있으므로 뽑지 않는다.

```sql
SELECT e.id, e.payment_id, p.channel, p.order_ref, e.sequence, e.event_type, e.state,
       e.attempt_count, e.last_result, e.created_at, e.next_attempt_at, e.event_id
FROM payment_lab.outbox_event e
JOIN payment_lab.payment p ON p.id = e.payment_id
WHERE e.state <> 'SENT'
ORDER BY e.payment_id, e.sequence;
```

| `last_result` | 상태 | 원인 |
|---|---|---|
| `HTTP_404` | `PARKED` | 주문 서비스에 그 주문이 없다. 모든 이벤트가 404면 주소의 경로가 틀린 것이다 |
| `HTTP_409` | `PARKED` | 앞 순번이 주문에 없다. 순서대로 보내는 한 생기지 않으며, 주문 DB를 예전 시점으로 되돌렸을 때 생긴다 |
| `HTTP_422` | `PARKED` | 이벤트가 주문과 맞지 않다(등록 식별자, 금액, 품목, 지난 순번, 같은 ID의 다른 본문). 주문 서비스 로그에서 `eventId`의 `result=REJECTED_…`를 본다 |
| `HTTP_400` | `PARKED` | 주문 서비스가 본문 형식을 거절했다. 두 서비스의 버전을 본다 |
| `CONNECT_FAILED`, `TIMEOUT`, `IO_ERROR`, `HTTP_5xx` | `PENDING` | 주문 서비스가 응답하지 않거나 실패한다. 1초, 5초, 15초, 30초(상한) 간격으로 횟수 제한 없이 다시 보낸다 |
| `HTTP_401` | `PENDING` | 두 서비스의 `ORDER_PAYMENT_EVENT_TOKEN`이 다르다. 고치면 다시 보내진다 |
| 그 밖의 `HTTP_…`, `CLIENT_ERROR` | `PENDING` | 주소(리다이렉트는 따르지 않는다)와 앱 로그를 본다 |

계속 5xx를 받는 이벤트가 많으면 **다른 이벤트도 늦어진다.** 실패할 때마다 그 스레드가 5초(`pause-on-failure`) 쉬기 때문이다. 유실은 아니며 지연 시간은 재지 않았다.

### 다시 보내기

원인을 없앤 뒤 운영 API로 다시 보낸다. `PARKED`와 `SENT`를 `PENDING`으로 돌린다. 본문은 고칠 수 없다.

```bash
curl -s -X POST http://localhost:8080/v1/ops/outbox-events/3/retry \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

200은 다시 보내기로 **예약했다**는 뜻이다(응답의 `lastResult`는 앞 전송의 값이다). 전송 작업이 켜져 있고 같은 결제의 앞 순번이 모두 `SENT`여야 실제로 나간다. 없는 ID는 404 `OUTBOX_EVENT_NOT_FOUND`, 이미 `PENDING`이면 409 `OUTBOX_EVENT_PENDING`이다. 바꾼 요청은 `ops_audit_log`에 남는다.

여러 건은 순번 순으로 하나씩 다시 보낸다. 주소의 경로가 틀려 모두 404로 격리된 경우라면 주소를 고쳐 앱을 다시 띄운 뒤 실행한다. 격리된 앞 이벤트를 보내면 기다리던 뒤 이벤트는 저절로 따라 나간다.

```bash
for id in $(docker exec payment-lab-mysql mysql -upaymentlab -ppaymentlab -N -e \
    "SELECT id FROM payment_lab.outbox_event WHERE state = 'PARKED' AND last_result = 'HTTP_404' ORDER BY payment_id, sequence" 2>/dev/null); do
  curl -s -w ' %{http_code}\n' -X POST http://localhost:8080/v1/ops/outbox-events/$id/retry \
    -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
done
```

### 두 DB 맞춰 보기

`payment_lab`과 `order_lab`을 함께 읽으므로 두 스키마를 읽을 수 있는 계정이 필요하다(개발용 compose에서는 root. `paymentlab`은 `order_lab`을 읽지 못한다).

```bash
docker exec -i payment-lab-mysql mysql -uroot -proot --table < recon.sql
```

`recon.sql`은 아래 내용이다. **세 조회 모두 0행이어야 한다.** 보내는 중인 이벤트가 있으면 잠깐 나올 수 있으므로 한 번 더 확인한다.

```sql
-- 1. 결제는 완료인데 주문은 대기
SELECT p.id AS payment_id, p.channel, p.order_ref, p.status AS payment_status, p.updated_at
FROM payment_lab.payment p
JOIN payment_lab.orders po ON po.channel = p.channel AND po.order_ref = p.order_ref
JOIN order_lab.orders o ON o.registration_id = po.registration_id
WHERE p.status IN ('PAID', 'CANCELING', 'CANCELED') AND o.status = 'PAYMENT_PENDING';

-- 2. 취소 누적액이 다름
SELECT p.id AS payment_id, o.channel, o.order_ref,
       SUM(g.canceled_amount) AS payment_canceled, o.canceled_amount AS order_canceled
FROM payment_lab.payment p
JOIN payment_lab.payment_leg g ON g.payment_id = p.id
JOIN order_lab.orders o ON o.payment_id = p.id
WHERE p.status IN ('PAID', 'CANCELING', 'CANCELED')
GROUP BY p.id, o.id
HAVING payment_canceled <> order_canceled;

-- 3. 결제에는 등록됐는데 주문 서비스에는 없음
SELECT po.id AS payment_order_id, po.channel, po.order_ref
FROM payment_lab.orders po
LEFT JOIN order_lab.orders o ON o.registration_id = po.registration_id
WHERE po.registration_id IS NOT NULL AND o.id IS NULL;
```

### 주문 DB를 예전 백업으로 되돌린 뒤

결제에는 `SENT`인 이벤트가 주문에는 없을 수 있다. 자동으로 맞춰지지 않는다.

1. 위 세 조회로 어긋난 주문을 확인한다.
2. 아래 SQL로 주문에 빠진 이벤트를 찾는다.

   ```sql
   SELECT e.id, e.payment_id, e.sequence, e.event_type, e.state, o.last_sequence
   FROM payment_lab.outbox_event e
   JOIN payment_lab.payment p ON p.id = e.payment_id
   JOIN order_lab.orders o ON o.registration_id = p.order_registration_id
   WHERE e.sequence > o.last_sequence
   ORDER BY e.payment_id, e.sequence;
   ```

3. 나온 순서(결제마다 순번이 빠른 것부터)대로 다시 보내기를 한다. `PENDING`인 것은 저절로 나가므로 건너뛴다. 앞 이벤트를 먼저 `PENDING`으로 돌리면 뒤 이벤트는 그것이 `SENT`가 될 때까지 기다린다. **뒤 이벤트를 먼저 보내면 409로 격리된다.**
4. 순서대로 해도, 다시 보내는 순간 뒤 이벤트가 이미 전송 중이면 먼저 도착해 409로 격리될 수 있다. 그러면 앞 이벤트가 `SENT`가 된 뒤 그것을 한 번 더 재시도한다.
5. 위 세 조회가 0행인지 다시 본다. 이미 반영된 것을 또 보내도 200이고 바뀌지 않는다.

- 오래된 `SENT`를 다시 보내면 나이를 `created_at`으로 재므로, 1분 안에 나가지 못하면 `OutboxStuck`이 켜진다.
- 백업 뒤에 만들어져 **주문 행까지 사라진 주문**은 3번 조회로 찾을 수만 있다. 다시 보내도 404로 격리되며 되살리는 절차는 없다.

## 라우팅과 결제사 장애 격리 (Phase 2c)

설계: `docs/superpowers/specs/2026-12-20-phase2c-routing-design.md`. 결정 요약은 `docs/spec/decisions.md`의 "Phase 2c 라우팅 결정"이다.

### Mock B 기동

결제사 B는 같은 Mock 이미지를 `MOCKPG_PROVIDER_ID=B`, 데이터베이스 `mockpg_b`로 하나 더 띄운 것이다. A와 승인 기록을 공유하지 않는다. `docker compose up -d --build`가 `mock-gateway-b`(호스트 포트 8092)까지 띄우고, `local` 프로파일이 `payment.gateway.providers.B.base-url`을 설정한다.

### 라우팅 정책

- 정책은 DB 두 테이블이다. `route_policy_version`(버전, `active`는 최대 1개)과 `route_policy_rule`(버전, `card_group`, `channel`, `provider`, `priority`). 한 `(version, card_group, channel)`에 묶인 규칙 행들이 PDF의 `RoutePolicy` 한 건이다. 시드는 `2026-12-20.1`이며 `('*','*') → [A, B]`, `('PREMIUM','*') → [B, A]`다.
- 일치 순서는 `(cardGroup, channel)` → `(cardGroup, '*')` → `('*', channel)` → `('*', '*')`이고, 처음 일치한 묶음의 결제사를 priority 순으로 쓴다. 활성 버전에는 `('*','*')` 규칙이 반드시 있어야 한다.
- 결제 요청의 선택 필드 `cardGroup`(`^[A-Z0-9_]{1,16}$`, 생략하면 `GENERAL`)이 카드 유형이다. 시도(`payment_attempt.route_policy_version`)와 결제(`payment.card_group`)를 함께 보면 그 시도의 경로 근거를 재현할 수 있다.
- **정책 변경 절차**: (1) 새 버전과 규칙을 넣는다(기존 버전은 고치지 않는다). (2) **한 트랜잭션에서** 기존 활성 버전을 `active = FALSE`, 새 버전을 `active = TRUE`로 바꾼다. 활성 버전이 0개나 2개인 순간은 커밋되지 않는다. (3) 각 인스턴스가 `payment.routing.refresh-interval`(기본 30초)을 **이전 갱신이 끝난 뒤의 대기 시간(fixedDelay)**으로 두고 다시 읽는다. 새 버전은 그다음 적재가 성공할 때 반영되므로 DB 지연이나 적재 실패가 있으면 기존 스냅샷이 30초보다 오래 유지될 수 있다. (4) 진행 중인 결제는 시작 때 읽은 구버전을 끝까지 쓰고 새 정책을 적용하지 않는다.
- **업그레이드**: V5는 A·B 시드 정책을 활성화한다. 결제사 B를 설정하고 올리거나, 기동 전에 A 단독 정책 버전을 넣고 활성으로 옮겨 둔다(설정되지 않은 결제사가 있으면 기동이 실패한다).
- 적재 검증에 실패하면(활성 버전이 하나가 아님, `('*','*')` 없음, 설정되지 않은 결제사 포함, 규칙의 `channel`이 `*`나 `ONLINE`·`POS`가 아님, `card_group`이 `*`나 `^[A-Z0-9_]{1,16}$`가 아님) 기동은 실패하고, 주기 갱신은 기존 캐시를 유지한 채 ERROR 로그(버전과 사유만)를 남긴다.
- **결제사를 라우팅에서 빼는 것(정책 변경)과 클라이언트 설정을 지우는 것은 다르다.** 새 정책에서 A를 빼도 A의 승인 원장을 가진 PAID 결제의 취소와 A의 미확정(SENDING·UNKNOWN) 시도 조회는 계속 A에서만 처리된다(B로 대체하지 않는다). 그래서 취소 가능한 원승인과 미확정 시도가 A를 참조하는 동안은 **같은 결제사 ID를 설정에 남기고, 같은 원장(같은 결제사 DB)을 가리키게 둔다.** 결제사 ID를 다른 PG의 원장에 **재사용하지 않는다**. 조회가 승인 기록을 못 찾고 `NOT_FOUND_FINAL`을 받아 실제 승인을 실패로 닫을 수 있다. 원장 매핑 오류가 의심되면 위 "결제사 승인 기록 보존 전제"의 대응 절차를 그대로 따른다(별도 절차는 없다).
- **기동 점검(`ProviderReferenceGuard`)**: 미확정 시도(`SENDING`·`UNKNOWN`, 승인·취소 모두)나 `PENDING` 복구 작업이 가리키는 시도의 결제사가 설정에 없으면(대소문자만 달라도) 기동이 실패한다(메시지에는 결제사 이름만. 배포 전 확인은 위 "배포 순서"). 승인 원장이 설정에 없는 결제사인 PAID 결제는 기동을 막지 않고 결제사 이름과 건수를 WARN 로그로 한 번 남긴다. 완료된 과거 거래에 설정을 영구히 강제하지 않기 위해서다. 그런 결제의 취소는 다른 결제사로 대체하지 않고 503 `PROVIDER_UNAVAILABLE`로 거절한다(취소 시도·멱등 행 없음).
- **설정 제거 전 점검 SQL**: 두 결과와 "배포 순서"의 Phase 5d 확인 SQL에 나온 결제사는 설정에서 지우지 않는다.

  ```sql
  -- 미확정 시도가 참조하는 결제사
  SELECT provider, operation, status, COUNT(*) FROM payment_attempt
  WHERE status IN ('SENDING', 'UNKNOWN') GROUP BY provider, operation, status;

  -- PAID 결제의 승인 원장 결제사(취소가 이 결제사로 간다)
  SELECT a.provider, COUNT(DISTINCT p.id) AS paid_payments
  FROM payment p
  JOIN payment_leg l ON l.payment_id = p.id
  JOIN payment_entry e ON e.leg_id = l.id AND e.action = 'AUTHORIZE'
  JOIN payment_attempt a ON a.id = e.attempt_id
  WHERE p.status = 'PAID' GROUP BY a.provider;
  ```

### Circuit Breaker와 Bulkhead

결제사마다 Circuit Breaker 하나와 Bulkhead 하나(Resilience4j)다. 보호 대상은 **승인 호출뿐**이다. 기본값은 `payment.gateway.resilience.*`로 바꾼다.

| 항목 | 기본값 |
|---|---|
| 슬라이딩 윈도(호출 수) | 20 |
| 최소 호출 수 | 10 |
| 장애율 임계 | 50% |
| OPEN 유지 | 30초 |
| HALF_OPEN 허용 호출 | 3 |
| Bulkhead 동시 호출 | 20, 대기 없음 |
| 매장 몫(`pos-reserved-concurrent-calls`) | 0(끔). 아래 "매장 몫 예약" |

집계 기준: 승인·거절(정상 응답)은 성공, Unknown(응답 timeout, 5xx, 형식 오류 등)과 연결 실패는 실패다. 회로·Bulkhead 거절은 호출하지 않았으므로 집계하지 않는다. 조회는 회로가 막지도 집계하지도 않는다. 회로가 `HALF_OPEN`에서 `CLOSED`가 되면 그 결제사의 복구 루프가 살아남으로 본다(위 "결제사별 루프, 정찰, 앞당기기"). 취소는 원승인 결제사 회로가 OPEN이면 접수 전 503으로 거절하지만, Bulkhead와 집계에서는 빠진다(허가를 쓰지 않는다). 작업자가 보내는 보상 취소는 회로 상태를 보지 않는다. 상태 전이는 WARN 로그(`회로 상태 전이 provider from to`)로 남는다. 상태는 인스턴스 메모리에 있어 인스턴스마다 따로 판단한다.

**자동 전이**: OPEN은 승인 트래픽이 없어도 30초 뒤 HALF_OPEN이 된다(라우터와 취소가 회로 상태만 읽으므로 트래픽을 기다리면 영영 닫히지 않는다). HALF_OPEN에서 승인은 후보로 남아 3건까지만 실제로 호출되고 그 결과로 CLOSED 또는 OPEN이 정해진다. 취소는 HALF_OPEN이면 진행하며 허가를 쓰지 않는다. 운영자나 테스트가 강제로 연 `FORCED_OPEN`은 자동으로 풀리지 않는다.

#### 매장 몫 예약 (Phase 6a, 기본 꺼짐)

**하는 일.** `payment.gateway.resilience.pos-reserved-concurrent-calls`는 결제사마다 Bulkhead 안에서 매장(POS) 몫으로 남길 자리 수다. 0보다 크면 온라인 승인은 (동시 호출 상한 − 매장 몫)까지만 나가고, 매장 승인은 전체 상한까지 쓴다. 온라인 상한에 걸린 승인도 사유는 `BULKHEAD_FULL`이고, 다음 결제사로 우회하며 보낼 곳이 없으면 `FAILED`다.

**켜는 법.** 기본값은 0이고 `application.yml`에도 적지 않았다. 앱을 띄울 때 인자 `--payment.gateway.resilience.pos-reserved-concurrent-calls=4`를 주거나 `application.yml`의 같은 이름에 적는다. 0 이상이고 `bulkhead-max-concurrent-calls`보다 작아야 하며, 아니면 앱이 기동하지 않는다. 0으로 되돌리면 온라인 상한이 없어진다.

**기본으로 켜지 않은 까닭과 대가**(개발용 노트북 한 대의 실측이며 운영 성능이 아니다. [측정 결과](performance/phase6a-channel-isolation.md), [ADR 0011](adr/0011-reserve-slots-for-pos.md))

- 결제사 응답 300ms, 온라인 초당 150건, 매장 5건: 매장 몫 4로 매장의 한도 실패가 486건(1,802건 중)에서 0건(1,801건 중)이 됐고, **온라인 `PAID`는 16.8% 줄었다**(44,737건에서 37,219건, 각 3회 합).
- 지연 100ms, 온라인 200건: 매장 몫 0은 모두 승인됐고, 4는 온라인 15건(0.06%)이 한도 때문에 실패했다(각 1회).
- **커넥션 풀의 병목은 풀지 못한다.** 매장 몫은 DB 커넥션을 남겨 두지 않는다. 지연 100ms에서는 온라인 초당 300건을 걸었을 때 처리량이 약 250건에서 멈추며 DB 커넥션 풀(기본 10개)이 승인 한도보다 먼저 막히고, 매장도 같은 풀을 쓴다. 그 상황에서 매장 결제가 얼마나 지켜지는지는 재지 않았다.

**볼 것.**

- `payment.gateway.bulkhead.online.available{provider}`(Prometheus: `payment_gateway_bulkhead_online_available`)는 온라인 상한의 남은 자리다. 매장 몫이 0이면 전체의 남은 자리와 같은 값이다. Grafana의 "Bulkhead 남은 자리" 패널에도 있다.
- `payment.attempt.results`의 `channel`, `result="NOT_SENT"`, `reason="BULKHEAD_FULL"`로 채널별 한도 거절을 본다.
- 알림 `AuthorizationFailureRatioHigh`는 한도에 걸려 보내지 않은 시도도 실패로 센다. 매장 몫을 켜면 견디는 부하에서도 계속 켜질 수 있다. 지연 100ms, 온라인 200건, 매장 5건에서 결제사 A의 한도 거절이 시도의 11.6%에서 25.8%로 늘어 기준 20%를 넘었고, 알림이 본 구간 14초 뒤부터 끝까지 켜져 있었다(끔에서는 한 번 잠깐). 그때도 온라인 결제의 99.9%는 승인됐다. 결제사 장애로 보기 전에 `reason`이 `BULKHEAD_FULL`인지 확인한다.
- 커넥션 풀은 `hikaricp.connections.*`로 함께 본다.

매장 몫은 인스턴스마다 따로 적용된다. 인스턴스가 N개면 결제사로 가는 동시 승인은 최대 20 × N건이다.

### 연결 실패 우회와 직접 연결 전제

연결이 성립하기 전의 실패(연결 거부, 연결 timeout, 이름 해석 실패)는 요청이 결제사에 도달하지 않았다고 보고 같은 결제 안에서 다음 후보로 우회한다. 응답 timeout 등 연결 성립 뒤의 실패는 도달했을 수 있어 우회하지 않고 202 UNKNOWN으로 복구 조회에 맡긴다.

이 판정은 앱과 결제사가 **직접 연결**일 때만 맞다. 중간에 L7 프록시나 로드밸런서가 있으면 앱의 연결 성공·실패가 결제사 도달 여부를 말해 주지 않는다. 그런 배포에서는 `payment.gateway.connect-failure-as-not-sent=false`로 둔다(기본 true). false이면 연결 실패를 Unknown으로 분류해 우회하지 않고 202 UNKNOWN → 복구 조회로 정리한다. 회로·Bulkhead 거절 우회는 호출을 시작하지 않은 것이 앱 안에서 확실하므로 이 설정과 무관하게 항상 켜져 있다.

**운영 주의**: JVM 속성 `jdk.httpclient.enableAllMethodRetry`는 꺼 둔 채로 둔다(기본값). `connect-failure-as-not-sent=true`와 함께 켜면 앱이 기동을 거부한다(빈 값 `-D...`도 켜진 것으로 본다). 이 가드는 JVM 시스템 속성만 확인하므로 `$JAVA_HOME/conf/net.properties`로도 켜면 안 된다. 켜면 이미 요청이 나갔을 수 있는 POST가 자동 재전송되고, 재전송 중 연결 실패가 나면 실제로는 도달했던 요청을 "보내지 않음"으로 잘못 분류해 이중 승인으로 이어질 수 있다. 정산 전송은 `connect-failure-as-not-sent` 값과 무관하게 전역 자동 재전송을 허용하지 않는다. 속성이 켜져 있으면 그 값이 `false`여도 앱이 기동하지 않는다.

### 503과 201 FAILED의 차이

| 상황 | 응답 | 같은 키 재요청 |
|---|---|---|
| 승인 경로 없음: 정책 후보가 모두 OPEN(`FORCED_OPEN` 포함) | 503 `PROVIDER_UNAVAILABLE`, 결제·멱등 행 없음 | 다시 처리된다(회로가 회복되면 같은 키로 승인된다) |
| 결제 생성 뒤 모든 후보가 NotSent(연결 실패, HALF_OPEN 허가 소진, Bulkhead 포화. 매장 몫을 켰으면 온라인 상한 포화도) | 201 FAILED. `orders.active_payment_id`는 그대로지만 그 결제가 FAILED라 새 결제가 허용되고 그때 교체된다. 이유는 시도들의 `not_sent_reason` | FAILED 재생. 다시 결제하려면 새 키 |
| 취소 대상(원승인) 결제사 회로 OPEN | 503 `PROVIDER_UNAVAILABLE`, 상태 변경 없음 | 회로가 회복되면 같은 키로 취소된다 |

503은 "새 결제나 새 취소를 만들려 했으나 보낼 곳이 없다"는 경우에만 나간다. 멱등 재생, 입력 검증, 활성 결제 검사, 취소 상태 판정이 503보다 먼저라서 장애 중에도 같은 키 재요청은 저장된 결과로, 없는 주문은 404로 응답한다. 취소 결제사는 활성 시도가 아니라 승인 원장에 연결된 시도로 정한다.

## 정산 대사 (Phase 4a·4b·4c·4d)

설계: `docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md`(매입까지), `docs/superpowers/specs/2026-12-25-phase4b-payout-deposit-design.md`(지급·입금), `docs/superpowers/specs/2026-12-25-phase4c-settlement-close-design.md`(영업일 마감), `docs/superpowers/specs/2026-12-25-phase4d-schedule-async-design.md`(스케줄·비동기 실행). 결정 요약은 `docs/spec/decisions.md`의 "Phase 4a 정산 대사 결정", "Phase 4b 지급·입금 대사 결정", "Phase 4c 영업일 마감 결정", "Phase 4d 스케줄·비동기 실행 결정"이다.

정산 작업은 결제·포인트 데이터를 읽기만 한다. 불일치는 `reconciliation_issue`에 거래·지급 그룹·입금 단위로 남기고 고치지 않는다. 검증이 끝난 지급 그룹은 영업일 마감이 스냅샷으로 확정한다.

### 4c에서 올리기 (V12)

- V12는 컬럼(`settlement_job_run.failure_code`·`failure_detail`, `import_file.downloaded_at`)과 테이블(`settlement_schedule_day`, `settlement_schedule_state`)을 더한다. 기존 행은 새 컬럼이 비어 있다.
- 스케줄을 끈 채(기본)여도 달라지는 동작: ①은 결제사가 연속 5건 응답하지 않으면 실패로 끝나고(502), 미확정 청구의 전송 순서가 바뀌고, 실행 소유를 잃은 것을 쓰기가 알아챈 작업은 500 대신 409 `SETTLEMENT_RUN_LOST`다.
- V12 이전에 적재한 지급 예정 파일은 내려받은 시각이 없다. 그런 파일이 `start-date` 이후 영업일에 있으면 스케줄이 그날의 ③을 한 번 더 실행한다.

### 4b에서 올리기 (V11)

- **활성이 아닌 수수료 정책 버전이 없어야 한다.** 있으면 V11은 첫 문장(`chk_settlement_policy_version_v11_all_active`)에서 실패하고 스키마는 바뀌지 않는다. 비활성 버전은 언제부터 적용할지 정할 수 없기 때문이다. 올리기 전에 확인한다.

  ```sql
  SELECT version FROM settlement_policy_version WHERE active = FALSE;
  ```

  V10이 넣는 것은 활성 버전 `1` 하나라, 손으로 행을 더하지 않았으면 결과가 비어 있다. 실패한 뒤에는 비활성 행을 정리하고 Flyway `repair`를 실행한 다음 다시 올린다(마이그레이션 테스트가 이 순서를 확인한다).
- 기존 버전은 적용 시작일 `1970-01-01`, 대사에 반영된 것으로 채워진다.
- V11은 정책 버전 컬럼의 정렬을 바이트 비교(`utf8mb4_0900_bin`)로 바꾼다. 그 전에 요율 행의 버전 값을 버전 행의 값과 바이트로 맞춘다(대소문자만 다른 값이 외래키를 만족하고 있었을 수 있다).
- **올리기 전에 백업한다.** MySQL의 DDL은 문장마다 커밋되므로 V11이 확인 문장 뒤에서 실패하면 일부만 바뀐 상태가 남을 수 있고, 실패한 자리에 따라 Flyway `repair`만으로는 다시 올릴 수 없다. 예를 들어 외래키를 지운 뒤 다시 걸기 전에 실패하면 다시 실행한 `DROP FOREIGN KEY`가 실패하고, `effective_from`을 더하고 `active`를 지운 뒤에 실패하면 첫 확인 문장이 실패한다. 그때는 백업에서 되돌린다.

### 4a에서 올리기 (V10)

- 앱과 Mock을 함께 올린다. 원천 파일의 머리행이 다섯 항목이 되어, 한쪽만 올리면 파일이 `HEADER_MISMATCH`로 거부된다.
- **`LOADING`으로 남은 `import_file`이 없어야 한다.** 있으면 V10은 첫 문장(`chk_import_file_v10_no_loading`)에서 실패하고 스키마는 바뀌지 않는다. 4a 형식의 중단 파일은 새 파서로 끝낼 수 없기 때문이다. 올리기 전에 확인한다.

  ```sql
  SELECT id, source_type, source, business_date FROM import_file WHERE status = 'LOADING';
  ```

  행이 있으면 4a 버전에서 같은 파일을 다시 적재해 끝낸 뒤 올린다.
- 이미 V10을 올려 실패했다면 Flyway 이력에 실패 행이 남는다. 파일을 끝낸 다음, 다시 올리기 전에 Flyway `repair`를 실행해야 한다(이 저장소에는 `repair`용 Gradle 작업이 없어 Flyway CLI나 API를 쓴다). 마이그레이션 테스트가 확인한 순서는 "파일 상태를 끝냄 → `repair` → `migrate`"이고 파일 상태는 SQL로 만들었다. 실패 행이 있는 DB에서 4a 버전이 기동하는지는 확인하지 않았다.
- V10 이전에 적재한 매입 결과에는 원승인 ID와 지급 그룹 ID가 없어 원승인 비교와 지급 계산에서 빠진다. 그 영업일의 파일을 새 형식으로 다시 받으면 `SOURCE_CONFLICT`가 된다.
  - **올린 뒤 첫 일별 실행의 D−1이 4a로 적재한 영업일이면 운영자가 따로 다시 받지 않아도 일어난다.** `IMPORT_*`는 D−1도 받으므로, 그 D−1 재수집에서 4a가 적재한 영업일의 파일을 새 형식으로 다시 받는다.
  - 남는 이슈: 이전에 적재한 매입 행마다 `SOURCE_CONFLICT` `OPEN`(파일은 `LOADED`가 된다. `detail`은 `ACQUIRED` 행이면 `originalExtTxId, payoutGroupId`, `REJECTED` 행이면 `originalExtTxId`), 그리고 그 지급 그룹의 지급 대상액이 우리 순매입액과 다르면 `PAYOUT_GROSS_MISMATCH` `OPEN`(그룹의 행이 모두 이전 적재분이면 예상 0, 실제 지급 대상액 전부. 매입과 환불이 상쇄되어 지급 대상액이 0인 그룹에는 생기지 않는다)이다.
  - 전환 때문에 생긴 것이며 결제사와의 실제 차이가 아니다. 두 유형 모두 `MANUAL`이라 4b까지는 닫을 수단이 없었다. 4c부터는 수동 종결로 닫는다(아래 "조정과 수동 종결").

### 일별 실행 순서

영업일 D가 끝난 뒤(D+1에) 아래 순서로 실행한다. 스케줄을 켜면 이 순서를 앱이 실행하고(아래 "일별 체인 스케줄"), 끄면(기본) 운영 API로 실행한다.

| 순서 | `jobType` | `provider` | 하는 일 |
|---|---|---|---|
| ① | `SUBMIT_ACQUISITION` | 결제사마다 | D의 끝까지 생긴 카드 원장의 매입 청구를 만들고, 아직 확정하지 못한 청구를 Mock에 보낸다 |
| ② | `IMPORT_TRANSACTIONS` | 결제사마다 | D와 D−1의 거래 내역 파일을 받아 적재한다 |
| ③ | `IMPORT_PAYOUTS` | 결제사마다 | D와 D−1의 지급 예정 파일을 받아 적재한다. **Mock은 D 이하의 영업일을 닫는다** |
| ④ | `IMPORT_ACQUISITIONS` | 결제사마다 | D와 D−1의 매입 결과 파일을 받아 적재한다. 닫힌 뒤라 최종본(`FINAL`)이다 |
| ⑤ | `RECONCILE` | 생략 | 승인 → 매입 → 입금 → 파일 도착 → 내부 점검 |
| ⑥ | `CLOSE_SETTLEMENT` | 보내면 400 | 검증된 지급 그룹을 D의 다음 회차로 확정한다. 대기 중인 조정도 들어간다. 오늘 영업일은 400이다 |

- ⑤는 이슈를 `settlement.reconcile.chunk-size`(기본 500) 단위의 묶음마다 커밋한다(입금·파일 도착·내부 점검은 단위마다). 중간에 실패하면 그 묶음만 롤백되고 앞서 커밋한 이슈는 남는다. 파일과 정책은 반영됐다고 표시하지 않으므로 같은 영업일로 ⑤를 다시 실행한다.
- **매입 전에 부분 취소(카드 승인액의 일부만 취소)한 날은 ①을 두 번 이상 실행한다.** 카드가 전액 취소됐으면 결제가 `PAID`여도 매입과 환불이 상계되고, 포인트만 취소했으면 환불 청구가 없다. 취소분의 환불 청구는 매입이 접수된 뒤에야 만들어진다. 응답이 정상이면 첫 실행은 환불을 미루고(`counts.deferred`) 두 번째 실행이 만들어 보낸다. 첫 실행에서 매입의 응답이 유실되면 두 번째 실행이 매입을 확정하고, 환불은 세 번째 실행에서야 나간다. 그러므로 횟수를 세지 말고, 같은 영업일로 **마지막 실행의 `counts.deferred`와 `counts.unknown`이 모두 0이 될 때까지** 실행한 뒤 ③으로 간다. 환불이 남은 채 넘어가면 그 환불은 이후 영업일의 ①에서 청구돼 늦게 매입되고, `ACQUISITION_LATE`가 열려 **그 지급 그룹은 운영자가 이슈를 수동 종결할 때까지 마감되지 않는다.** 스케줄을 켰으면 청구 기한(`settlement.schedule.submit-wait`) 안에서는 ①을 스스로 다시 실행한다. 기한을 넘기면 같은 일이 생긴다.
- ⑥은 ⑤ 뒤에 실행한다. 확정할 것이 없으면 회차를 만들지 않고 성공한다. 몇 번이든 실행할 수 있다.
그 뒤 입금일마다 은행 입금 파일을 업로드하고, 이후 영업일의 `RECONCILE`이 새 원천과 열린 이슈를 다시 평가한다.

> **③을 ①보다 먼저 실행하지 않는다.** D가 닫힌 뒤에 접수되는 D의 청구는 전부 D+1의 매입이 되어 `ACQUISITION_LATE`로 남는다. 데이터가 망가지지는 않지만 되돌릴 수 없다.

- ④를 ③보다 먼저 실행하면 `PARTIAL` 파일이 적재되고 그 그룹은 `PAYOUT_UNVERIFIED` 대기가 된다. ③ 뒤에 ④를 다시 실행하거나, 다음 날의 ④가 D의 파일을 D−1로 다시 받으면 풀린다.
- 설정된 결제사(`payment.gateway.providers`) **전부**에 ②③④를 실행한다. 거래가 없는 결제사도 빈 파일이 적재돼야 `SOURCE_FILE_MISSING`이 남지 않는다.
- **영업일마다 ⑤를 실행한다.** 파일 미도착(`SOURCE_FILE_MISSING`)은 대사를 실행한 영업일에 대해서만 생긴다. 입금 파일은 기대하지 않는다(입금이 없는 날이 정상일 수 있다).
- 다시 실행해도 청구·원천 레코드·이슈는 중복되지 않는다. 순서를 어기면 대기 이슈가 생길 수 있고 빠진 작업을 실행한 뒤의 대사에서 풀린다(위 ①·③의 순서는 예외다). 매입 영업일이 원장 영업일보다 늦으면 `ACQUISITION_LATE`가 남는다(①을 거른 날의 건도 지연으로 남는다).
- 결과를 확정하지 못한 청구(`UNKNOWN`)는 다음 ① 실행이 같은 `requestId`로 다시 보낸다.
- `FAILED`로 끝난 `IMPORT_*` 실행은 같은 영업일로 다시 실행한다(스케줄을 켰으면 `OPEN`인 영업일의 끝나지 않은 단계는 주기가 다시 실행한다. `BLOCKED`인 단계는 빼고다. 결제사가 고친 파일을 내놓아도 그 단계는 주기가 받아 오지 않는다. 아래 "멈춘 까닭 보기"). 파일이 거부된 것(`SOURCE_FILE_REJECTED`)이고 결제사가 같은 바이트를 주면 다시 실행해도 같으므로 원인을 고치고 재검증하거나 고친 파일을 업로드한다(아래 "원천 파일 조회와 재검증"). D−1의 재수신만 실패했고 D−1 파일이 전에 적재돼 있으면 `SOURCE_FILE_MISSING`은 생기지 않으므로 실행 기록에서 확인해야 한다.

**지급 예정 내려받기가 여러 날 실패했을 때**

- 스케줄을 켠 경우: `start-date` 이후이고 `lookback-days` 안인 영업일은 주기가 간격을 늘려 가며 ③을 다시 실행하고, 성공하면 ④⑤⑥을 이어서 실행한다. 사람이 할 일은 없다. `EXPIRED`가 됐거나 `start-date`보다 앞선 영업일은 아래 절차를 따른다. 파일이 거부돼 `BLOCKED`가 된 단계는 "멈춘 까닭 보기"를 따른다.
- 스케줄을 끈 경우: 일별 실행은 D와 D−1만 받으므로, 이틀 연속(D+1, D+2) 실패하면 D의 지급 예정은 저절로 들어오지 않는다(실패가 더 이어지면 그 사이 영업일도 같다). 기한이 지나면 그 영업일의 `SOURCE_FILE_MISSING`과 `PAYOUT_MISSING`이 `OPEN`으로 드러난다. 빠진 영업일 D마다 `IMPORT_PAYOUTS(D)`와 `IMPORT_ACQUISITIONS(D)`를 순서대로 실행한 뒤 `RECONCILE`을 실행한다(열린 이슈는 어느 영업일의 대사에서든 다시 평가된다). 그 사이 늦게 접수된 청구는 "처음 접수한 날 − 1일" 하한 때문에 접수한 날의 일별 실행 ④가 받는 범위 안에 기록된다.

### 일별 체인 스케줄

`settlement.schedule.enabled`(기본 `false`)를 켜면 영업일이 끝나고 `start-delay`(기본 10분)가 지난 뒤 위 ①~⑥을 앱이 실행한다. 켤 때는 첫 영업일 `start-date`가 필수이고 없으면 기동에 실패한다.

```bash
./gradlew bootRun --args='--spring.profiles.active=local --settlement.schedule.enabled=true --settlement.schedule.start-date=2026-12-23'
```

- **`start-date`를 정할 때**: 스케줄은 그보다 앞선 영업일을 열지 않는다. 다만 `start-date`의 ①은 그 영업일까지의 청구 없는 카드 원장 전부로 청구를 만든다. 앞선 영업일의 마감은 사람이 처리한다.
- 주기는 전용 스레드에서 `poll-interval`(기본 1분)마다 돈다. 켜고 끄는 API는 없다.
- 영업일마다 결제사별로 ①\~④ 가운데 끝나지 않은 것만 실행하고 ⑤⑥을 실행한다. 사람이 실행해 끝낸 단계는 다시 실행하지 않는다. 실행 기록의 실행자는 `system:scheduler`다(`GET /job-runs?triggeredBy=system:scheduler`).
- 한 결제사가 실패해도 다른 결제사의 단계와 ⑤⑥은 진행한다. 빠진 그룹은 다음 회차가 확정한다.
- ①이 끝나지 않은 결제사의 ③은 `D의 끝 + submit-wait`(기본 24시간)까지 미룬다. 지나면 ①을 그만두고 ③을 실행한다.
- 끝나지 않은 영업일은 간격을 두 배씩 늘려(`retry-min` 1분 \~ `retry-max` 1시간) 다시 본다. `lookback-days`(기본 7)보다 오래되면 `EXPIRED`가 되어 더 실행하지 않는다.
- 중단된 마감 회차(`PREPARED`)는 스케줄이 이어 간다. 포기는 하지 않는다.

**켠 뒤에 사람이 할 일**

| 할 일 | 방법 |
|---|---|
| 은행 입금 파일 업로드 | `POST /source-files?type=DEPOSITS`. 스케줄은 입금을 받아 오지 않는다 |
| 이슈 조사와 수동 종결 | 아래 "조정과 수동 종결". 종결 뒤의 마감은 스케줄이 다음 시도에서 실행한다 |
| 조정 기록 | 같은 곳. 다음에 준비되는 마감 회차에 들어간다 |
| 막힌 파일의 재검증 | 아래 "원천 파일 조회와 재검증" |
| `EXPIRED` 영업일 처리 | 아래 "`EXPIRED`가 된 영업일" |

수동 종결과 조정은 그 영업일의 다음 시도에서 반영된다. `retry-max`는 다음 시도 시각을 정하는 간격의 상한이지 반영까지의 상한이 아니다. 주기 간격, 앞선 영업일의 처리, 미완료 회차, 배타로 더 늦어질 수 있고, `DONE` 뒤의 조정은 다음 영업일의 마감까지 기다린다. 급하면 `POST /jobs`로 ⑥을 직접 실행한다. `DONE`이 된 영업일은 다시 보지 않으므로, 그 뒤에 생긴 그 영업일의 후보(늦게 업로드한 지급 예정 등)도 ⑥을 직접 실행한다.

**하루 넘게 밀린 청구**: 앱이 며칠 내려가 있었다면 오래된 영업일의 ①은 기한이 지나 실행하지 않고, 그 원장은 가장 최근 영업일의 ①이 청구한다. 그 건은 `ACQUISITION_LATE`로 드러나고, 든 그룹은 이슈를 수동 종결해야 확정된다.

**마감 회차를 포기할 때**: 스케줄이 켜져 있고 그 영업일 행이 `OPEN`이면, 포기 뒤의 주기(그 영업일의 다음 시도 시각이 지난 첫 주기)가 같은 영업일을 새 회차로 다시 마감한다. 그 영업일의 마감을 막으려면 **포기하기 전에** 스케줄을 끄고 다시 띄운 뒤 포기한다. 새 회차가 `CLOSED`가 되면 되돌릴 수 없다. 마감 실행의 lease가 남아 있으면 포기는 409 `SETTLEMENT_JOB_RUNNING`이다.

#### 멈춘 까닭 보기

```bash
# 영업일 행 목록. status(OPEN·DONE·EXPIRED), from, to, page, size 지원. 최근 영업일부터다
curl -s 'http://localhost:8080/v1/ops/settlement/schedule/days?status=OPEN' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 영업일 하나의 행과 지금의 판정
curl -s http://localhost:8080/v1/ops/settlement/schedule/days/2026-12-23 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

하루 응답의 `day`는 행(`status`, `attempts`, `nextAttemptAt`, `lastDetail` 등)이고, 나머지는 **조회 시점**에 주기와 같은 코드로 계산한 값이다. `providers[].steps[]`(`step`, `state`, `cause`), `submitDeadline`, `submitDeadlinePassed`, `unmet`, `prepared`(끝나지 않은 마감 회차), `candidates`·`included`·`excluded`, `pendingAdjustments`다. `prepared`가 있으면 후보 수는 평가하지 않아 0이다. 행이 없는 영업일은 404 `SCHEDULE_DAY_NOT_FOUND`다. 스케줄이 꺼져 있어도 조회된다.

`step`은 `SUBMIT`(①), `TRANSACTIONS`(②), `PAYOUTS`(③), `ACQUISITIONS`(④)다.

| `state` | 뜻 |
|---|---|
| `DONE` | 끝났다 |
| `RUN` | 다음 시도에 실행한다. 직전에 실패했어도 여기다 |
| `WAITING` | 앞선 일을 기다린다 |
| `WAIVED` | ①의 기한이 지나 넘어갔다 |
| `BLOCKED` | 다시 실행해도 끝나지 않는다. 운영자가 필요하다 |

| `cause` | 뜻 | 대응 |
|---|---|---|
| `SUBMIT_DEADLINE_PASSED` | ①의 기한 경과 | 없다. 남은 청구는 뒤 영업일의 ①이 보낸다 |
| `SUBMIT_PENDING` | ③이 그날의 ①을 기다린다 | ①의 실패 원인을 본다 |
| `EARLIER_DAY_SUBMIT_PENDING` | ③이 앞선 영업일의 ①을 기다린다 | 앞선 영업일을 본다 |
| `PAYOUTS_PENDING` | ④가 ③을 기다린다 | ③의 상태를 본다 |
| `REJECTED_FILE` | 결제사에서 받은 그 영업일의 파일이 거부됐다 | 원인을 고친 뒤 재검증하거나, 고친 파일을 업로드한다. 결제사가 파일을 고쳐 내놓았으면 `IMPORT_*`를 직접 실행한다 |
| `STUCK_LOADING_FILE` | 끝낼 수 없는 중단 파일이 그 출처의 적재를 모두 막는다 | 그 `LOADING` 파일을 재검증한다 |

`lastDetail`은 마지막 시도에서 끝나지 않은 것의 요약이다. 예: `B:SUBMIT=RUN,B:PAYOUTS=WAITING(SUBMIT_PENDING),B:ACQUISITIONS=WAITING(PAYOUTS_PENDING)`

- 끝나지 않은 단계는 `결제사:단계=상태(까닭)`이고, 그 시도에서 실패했으면 `!실패코드`가 붙는다. 결제사 사이는 `;`다.
- 실행이 중단 처리돼(소유 상실) 끝난 단계는 `!RUN_LOST`다. 실행 기록은 `ABANDONED`이고 `failureCode`가 없다.
- 단계의 시작이 배타나 미완료 회차에 걸려 멈추면, 그 시도에서 실패한 단계가 있었거나 부른 ①~④가 끝나지 않고 `RUN`으로 남았을 때 횟수를 올리고 요약을 적으며 재시도 간격을 늘린다. 그렇지 않으면 횟수를 올리지 않고 요약도 바꾸지 않는다. 판정에서 미완료 회차가 보여 멈추는 경우도 횟수와 요약을 바꾸지 않는다.
- 뒤에 `unmet=`(채우지 못한 마감 선행 조건), `excluded=`(제외된 후보 수), `prepared=`(남은 회차 ID), `failed=`(실패한 ⑤⑥, 예: `failed=CLOSE_SETTLEMENT!INTERNAL_ERROR`)가 `;`로 이어진다.
- `DONE`이면 비어 있고, `EXPIRED`에는 마지막 요약이 남는다.

#### `EXPIRED`가 된 영업일

스케줄로 되돌릴 수 없다. `GET /schedule/days/{날짜}`에서 끝나지 않은 단계를 확인하고, 막힌 파일을 풀고, `POST /jobs`로 남은 단계를 위 "일별 실행 순서"대로 실행한 뒤 ⑤⑥을 실행한다. 영업일 행은 `EXPIRED`로 남는다.

### 정산 운영 API

인증 헤더는 위 "운영 API"와 같다. 아래 예시의 `2026-12-23`은 이미 끝난 영업일이어야 한다.

```bash
# ① 매입 청구 (결제사 A. B도 같은 방식). 요청 본문의 네 값 중 reason은 1~200자 필수다
curl -s -X POST http://localhost:8080/v1/ops/settlement/jobs \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"jobType":"SUBMIT_ACQUISITION","businessDate":"2026-12-23","provider":"A","reason":"일별 정산"}'

# ②③④ 원천 파일 내려받기·적재: jobType만 IMPORT_TRANSACTIONS, IMPORT_PAYOUTS, IMPORT_ACQUISITIONS로 바꾼다

# ⑤ 대사. provider를 보내면 400이다
curl -s -X POST http://localhost:8080/v1/ops/settlement/jobs \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"jobType":"RECONCILE","businessDate":"2026-12-23","reason":"일별 정산"}'

# 파일 직접 업로드. type은 TRANSACTIONS | ACQUISITIONS | PAYOUTS | DEPOSITS, 본문은 CSV 바이트 그대로다
curl -s -X POST 'http://localhost:8080/v1/ops/settlement/source-files?type=TRANSACTIONS&source=A&businessDate=2026-12-23&reason=manual-upload' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: text/csv' --data-binary @transactions-A-2026-12-23.csv

# 은행 입금 파일 업로드. source는 settlement.bank-account-ref와 같아야 하고 businessDate는 입금일이다(오늘도 받는다)
curl -s -X POST 'http://localhost:8080/v1/ops/settlement/source-files?type=DEPOSITS&source=BANK-001&businessDate=2026-12-25&reason=bank-file' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: text/csv' --data-binary @deposits-2026-12-25.csv

# 지급 그룹 목록(결제사·매입 영업일)
curl -s 'http://localhost:8080/v1/ops/settlement/payout-groups?provider=A&businessDate=2026-12-23' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 지급 그룹 상세. 그룹 ID는 목록의 payoutGroupId다
curl -s -G http://localhost:8080/v1/ops/settlement/payout-groups/detail \
  --data-urlencode 'provider=A' --data-urlencode "payoutGroupId=$PAYOUT_GROUP_ID" \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 실행 기록. jobType, businessDate, status(RUNNING·SUCCEEDED·FAILED·ABANDONED), triggeredBy, page, size 지원
curl -s 'http://localhost:8080/v1/ops/settlement/job-runs?businessDate=2026-12-23' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 실행 기록 한 건
curl -s http://localhost:8080/v1/ops/settlement/job-runs/1 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 이슈 목록. stage, issueType, status, handling, provider, from, to(영업일), page, size 지원
curl -s 'http://localhost:8080/v1/ops/settlement/issues?status=OPEN&handling=MANUAL' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 이슈 한 건
curl -s http://localhost:8080/v1/ops/settlement/issues/1 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

지급 그룹 상세는 지급 예정, 매입 영업일, 최종본 적재 여부, 우리 순매입액·수수료, 지급 대상액, 예상 입금액, 입금 합계, 적용한 정책 버전과 요율, 구성 거래(지급 계산에서 빠졌다면 사유), 입금, 이슈를 보여 준다. 값은 대사와 같은 코드로 **조회 시점**에 계산하므로 대사가 본 값과 다를 수 있다. 아무것도 쓰지 않는다.

- 상세의 이슈 목록은 그 그룹 참조(`PAYOUT:…`)의 이슈만이다. 지급 예정 행에서 난 `SOURCE_CONFLICT`는 `GET /issues?stage=DEPOSIT`로 본다.
- 상세의 정책 버전과 요율은 마감된 그룹이면 확정 항목에 적힌 값이고, 아니면 매입 영업일에 적용하는 버전이다. 마감된 그룹은 `close`에 회차 ID·영업일·회차 번호가 실린다.
- 목록의 `unresolvedIssues`는 `WAITING`·`OPEN` 이슈 수다.

작업·업로드의 200 응답은 `runId`, `jobType`, `businessDate`, `scope`(결제사 ID, `IMPORT_DEPOSITS` 입금 업로드는 은행 계좌 참조, 대사는 `*`), `status`, `counts`(처리 건수)다. 대사의 `counts`(`authKeys`, `entries`, `orphans`, `payoutGroups`, `deposits`, `files`)는 판정한 수가 아니라 평가 대상으로 모은 수다. 그래서 `payoutGroups`에는 입금의 `payoutRef`가 가리키지만 지급 예정도 매입 결과도 없는 그룹이 들어갈 수 있다(그런 그룹은 판정하지 않고, 입금은 `UNMATCHED_DEPOSIT`으로 남는다). 실패한 실행의 마지막 커밋 건수는 실행 기록의 `summary`에 남는다. 페이지는 `page`(0부터)와 `size`(1~100, 기본 20)다.

| 응답 | 의미 |
|---|---|
| 200 | 작업 성공. 결과를 확정하지 못한 청구가 남아도 성공이다(`counts.unknown`) |
| 400 `INVALID_REQUEST` | 형식 오류. 오늘 이후의 영업일, 끝나지 않은 영업일의 청구·적재, 설정에 없는 결제사, 빈 업로드 본문, `IMPORT_DEPOSITS` 작업(입금은 업로드뿐), 입금 업로드의 `source`가 계좌 참조와 다름이나 미래 날짜 등. 대사와 입금 업로드는 오늘 영업일도 받는다 |
| 400 `SOURCE_FILE_REJECTED` | 파일 검증 실패. 본문 `reason`에 사유, `phase`에 거부한 단계(`LOAD`·`PRECOMPLETION`·`REVALIDATION`), 파일 행이 있으면 `importFileId`에 거부된 파일. 파일 전체를 거부하며 레코드는 0건이다. `PRECOMPLETION`은 올린 파일이 아니라 남아 있던 `LOADING` 파일의 거부이고, 그 파일이 넣어 둔 행은 재검증할 때까지 남는다(대사에는 보이지 않는다) |
| 401 | 운영 API 인증 실패 |
| 404 `ISSUE_NOT_FOUND` | 없는 이슈 |
| 404 `PAYOUT_GROUP_NOT_FOUND` | 없는 지급 그룹 |
| 404 `SETTLEMENT_CLOSE_NOT_FOUND` | 없는 마감 회차 |
| 404 `SETTLEMENT_ITEM_NOT_FOUND` | 확정한 그룹 항목이나 그 구성 거래가 없다(항목 상세, 조정 기록) |
| 404 `ADJUSTMENT_NOT_FOUND` | 수동 종결에 적은 조정 참조가 없다 |
| 409 `SETTLEMENT_CLOSE_NOT_ABORTABLE` | `PREPARED`가 아닌 회차의 포기 |
| 409 `ADJUSTMENT_REF_CONFLICT` | 같은 `adjustmentRef`가 다른 내용으로 있다 |
| 409 `FEE_POLICY_VERSION_CONFLICT` | 같은 정책 버전이 다른 내용으로 있다 |
| 409 `ISSUE_NOT_OPEN` | `OPEN`이 아닌 이슈의 수동 종결 |
| 409 `SETTLEMENT_CLOSE_IN_PROGRESS` | 끝나지 않은 마감 회차가 있다. 본문 `settlementRunId`·`businessDate`가 그 회차다. 아래 "중단된 마감" |
| 409 `SETTLEMENT_CLOSE_NOT_READY` | 마감의 선행 조건을 채우지 못했다. 본문 `unmet`. 아래 "마감이 거부될 때" |
| 202 | 비동기 작업을 시작했다(`async: true`). 결과는 실행 기록으로 본다 |
| 404 `SETTLEMENT_JOB_RUN_NOT_FOUND` | 없는 실행 기록 |
| 404 `SOURCE_FILE_NOT_FOUND` | 재검증 대상 파일이 없다 |
| 404 `SCHEDULE_DAY_NOT_FOUND` | 일별 체인의 행이 없는 영업일 |
| 409 `SOURCE_FILE_ALREADY_LOADED` | 이미 `LOADED`인 파일의 재검증 |
| 409 `SETTLEMENT_RUN_LOST` | lease가 지나 실행이 중단 처리됐다. 본문 `runId`의 기록을 확인하고 다시 실행한다. 커밋된 청크는 유효하다. 소유를 잃은 것을 **쓰기가 알아챘을 때**의 응답이다. 소유를 잃은 뒤 본문이 자기 이유로 실패하면 응답은 그 실패의 코드이고, 실행 기록은 실패 코드 없는 `ABANDONED`로 남는다(`GET /job-runs/{id}`로 확인한다) |
| 502 `SETTLEMENT_PROVIDER_UNRESPONSIVE` | 결제사가 연속으로 응답하지 않아 ①을 멈췄다. 보낸 청구의 결과는 남고, 결제사가 회복되면 다시 실행한다 |
| 503 `SETTLEMENT_ASYNC_BUSY` | 비동기 실행의 여유가 없다. 실행 기록이 없으므로 잠시 뒤 다시 요청한다 |
| 409 `SETTLEMENT_JOB_RUNNING` | 배타 관계인 작업이 실행 중이다. 대사와 마감은 다른 모든 정산 작업과, 그 밖의 작업은 같은 (작업 종류, 출처)끼리 배타다. 출처는 결제사 ID이고 입금 업로드는 계좌 참조다 |
| 415 | 업로드의 `Content-Type`이 `text/csv`가 아니다 |
| 502 `SETTLEMENT_SOURCE_UNAVAILABLE` | 결제사에서 파일을 받지 못했다. 실행은 `FAILED`이고, D와 D−1 중 받은 파일의 적재는 유효하다. 다시 실행한다 |

프로세스가 죽어 `RUNNING`으로 남은 실행은 lease(`settlement.job.lease`, 기본 10분)가 지난 뒤의 새 실행이 `ABANDONED`로 바꾸고 시작한다.

**한계**

- `POST /jobs`는 기본이 동기라 입력이 크면 응답이 늦다. `async`로 피할 수 있지만 업로드와 재검증은 동기로만 돈다.
- 상한(`settlement.import.max-file-bytes`, 기본 20MB)을 크게 넘는 업로드는 서버가 본문을 다 읽지 않고 400을 쓰므로, Tomcat `max-swallow-size`(기본 2MB) 때문에 클라이언트가 400 대신 연결 끊김을 볼 수 있다(실제 서버로 확인하지는 않았다).

### 비동기 실행

`POST /jobs`에 `"async": true`를 더하면 시작만 하고 202를 답한다. `true`·`false`만 받고(문자열이나 숫자는 400) 생략과 `null`은 동기다.

```bash
curl -i -X POST http://localhost:8080/v1/ops/settlement/jobs \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"jobType":"RECONCILE","businessDate":"2026-12-23","reason":"일별 정산","async":true}'
# 202 Accepted
# Location: /v1/ops/settlement/job-runs/{runId}
# 본문의 status는 RUNNING, counts는 비어 있다

curl -s http://localhost:8080/v1/ops/settlement/job-runs/1 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

- `status`가 `RUNNING`이 아닐 때까지 조회한다. 건수는 `summary`, 실패 사유는 `failureCode`다.
- `leaseExpired`가 참이면 `RUNNING`인데 lease가 지난 것이다. 앱이 내려가 멈췄을 수 있다. 확정은 아니며 다음 작업이 시작할 때 `ABANDONED`로 바뀐다. 비동기 실행은 저절로 이어지지 않으므로 다시 요청한다.
- 검증 실패(400)와 시작의 409는 동기 요청처럼 바로 답한다. 그 뒤의 실패는 실행 기록에만 남는다.
- 동시에 받는 비동기 작업은 `settlement.job.async-threads`개다. 넘으면 503 `SETTLEMENT_ASYNC_BUSY`다.

**실패 사유 읽기**: `FAILED` 실행의 `failureCode`는 `SETTLEMENT_SOURCE_UNAVAILABLE`, `SOURCE_FILE_REJECTED`, `SETTLEMENT_PROVIDER_UNRESPONSIVE`, `SETTLEMENT_CLOSE_NOT_READY`, `INTERNAL_ERROR`(그 밖. 로그를 본다) 가운데 하나다. 앞의 두 코드에는 `failureDetail`이 붙는다.

```
date=2026-12-22 reason=UNEXPECTED_HTTP_STATUS;date=2026-12-23 reason=MERCHANT_MISMATCH file=12
```

실패한 파일마다 `;`로 나눈다. `file`은 파일 행의 ID(행이 없으면 생략), `phase=PRECOMPLETION`은 남아 있던 `LOADING` 파일을 끝내다 거부된 것, `phase=REVALIDATION`은 재검증에서 거부된 것이다.

### 원천 파일 조회와 재검증

```bash
# 파일 목록. type, source, businessDate, status(LOADING·LOADED·REJECTED), page, size 지원. 원본 바이트는 싣지 않는다
curl -s 'http://localhost:8080/v1/ops/settlement/source-files?status=REJECTED' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 저장해 둔 원본을 지금의 규칙으로 다시 판정한다
curl -s -X POST http://localhost:8080/v1/ops/settlement/source-files/12/revalidate \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"reason":"business-zone 설정 수정"}'
```

- 대상은 `LOADING`과 `REJECTED` 파일이다. 통과하면 `LOADED`가 되고 다음 대사가 평가한다(그 전에는 마감할 수 없다). 응답은 작업 응답과 같고 `counts.importFileId`가 대상이다.
- 거부되면 400 `SOURCE_FILE_REJECTED`(`reason`, `phase`, `importFileId`)다. 중단 파일(`LOADING`)은 그 파일이 넣은 행을 지우고 `REJECTED`가 된다. 그러면 그 출처의 다른 파일이 다시 적재된다.
- `REJECTED` 파일을 재검증할 때 같은 종류·출처에 끝낼 수 없는 `LOADING` 파일이 있으면 그것 때문에 400이 난다. 본문의 `phase`가 `PRECOMPLETION`이면 `importFileId`의 파일을 먼저 재검증한다.
- 설정(`business-zone`, `merchant-id`)을 잘못 둬서 거부된 파일은 설정을 고쳐 다시 띄운 뒤 재검증한다. 규칙상 받을 수 없는 파일은 고친 파일을 업로드한다.
- 같은 출처의 적재나 대사·마감이 실행 중이면 409 `SETTLEMENT_JOB_RUNNING`, 미완료 마감 회차가 있으면 409 `SETTLEMENT_CLOSE_IN_PROGRESS`다.

### 영업일 마감

⑥의 실행은 다른 작업과 같은 `POST /jobs`다. 응답의 `counts`는 `settlementRunId`, `revision`(회차를 만들었거나 이어 갔을 때), `candidates`, `included`, `excluded`, `adjustments`, `lines`다.

```bash
# ⑥ 영업일 마감. provider를 보내면 400이다
curl -s -X POST http://localhost:8080/v1/ops/settlement/jobs \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"jobType":"CLOSE_SETTLEMENT","businessDate":"2026-12-23","reason":"일별 마감"}'

# 마감하면 어떻게 되는지 미리 본다. 아무것도 쓰지 않는다
curl -s 'http://localhost:8080/v1/ops/settlement/closes/candidates?businessDate=2026-12-23' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 회차 목록(businessDate, status=PREPARED·CLOSED·ABORTED, page, size), 회차 하나와 대상, 회차의 항목
curl -s 'http://localhost:8080/v1/ops/settlement/closes?businessDate=2026-12-23' \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
curl -s http://localhost:8080/v1/ops/settlement/closes/1 \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
curl -s http://localhost:8080/v1/ops/settlement/closes/1/items \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'

# 확정한 그룹 하나의 항목, 구성 거래 행, 그 항목에 대한 조정
curl -s -G http://localhost:8080/v1/ops/settlement/closes/items/detail \
  --data-urlencode 'provider=A' --data-urlencode "payoutGroupId=$PAYOUT_GROUP_ID" \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

#### 마감이 거부될 때

409 `SETTLEMENT_CLOSE_NOT_READY`의 `unmet`에 따라 대응한다. 실행 기록에는 `FAILED`로 남고 회차는 만들지 않는다.

| `unmet` | 뜻 | 대응 |
|---|---|---|
| `NO_RECONCILE_OF_DATE` | 그 영업일의 성공한 대사가 없다 | ⑤를 실행한다 |
| `JOB_AFTER_RECONCILE` | 마지막으로 성공한 대사 뒤에 청구·적재 작업(실패 포함, 업로드 포함)을 시작했다 | 대사를 다시 실행한다. 영업일은 가리지 않는다 |
| `UNRECONCILED_FILE` | 대사에 반영되지 않은 적재 파일이 있다 | 대사를 실행한다 |
| `UNRECONCILED_POLICY` | 대사에 반영되지 않은 정책 버전이 있다 | 대사를 실행한다 |

마감은 성공했는데 어떤 그룹이 빠졌다면 `GET /closes/{id}`의 대상이나 후보 조회의 `exclusionReason`을 본다. 후보 조회는 미해결 이슈 ID(`openIssueIds`), 선행 조건(`unmet`), 적용할 정책 버전, 대기 중인 조정 수도 보여 준다. 조회 시점의 값이라 실제 마감 때와 다를 수 있다.

| `exclusionReason` | 뜻 | 대응 |
|---|---|---|
| `NO_PAYOUT` | 지급 예정이 없다 | `IMPORT_PAYOUTS`를 실행하고 대사한다 |
| `NOT_FINAL` | 매입 결과 최종본이 없다. 수동 종결로는 풀리지 않는다 | `IMPORT_PAYOUTS` 뒤에 `IMPORT_ACQUISITIONS`를 실행하고 대사한다 |
| `NO_FEE_RULE` | 적용할 정책 버전에 그 결제사의 요율이 없다 | 요율이 있는 버전을 등록하고 대사한다. 수동 종결로는 풀리지 않는다 |
| `AMOUNT_OVERFLOW` | 금액 합산이 `long`을 넘는다 | 마감할 수단이 없다 |
| `OPEN_ISSUE` | 그 그룹에 딸린 이슈가 `WAITING`·`OPEN`이다 | 이슈를 해결해 대사하거나, 조사한 뒤 `OPEN` 이슈를 수동 종결한다 |
| `VERDICT_CHANGED` | 지금 다시 판정한 결과가 저장된 이슈와 다르다 | 대사를 다시 실행한다. 그래도 남으면 결함이다 |

#### 중단된 마감

마감이 준비 단계를 커밋한 뒤에 죽으면 `PREPARED` 회차가 남는다. 준비가 커밋되기 전에 죽었으면 회차도 대상도 남지 않고, 다시 실행하면 선행 조건부터 새로 준비한다(`GET /closes?status=PREPARED`가 비어 있다). `PREPARED` 회차가 남아 있는 동안 청구·적재(업로드 포함)·대사와 다른 영업일의 마감은 409 `SETTLEMENT_CLOSE_IN_PROGRESS`다. `GET /closes?status=PREPARED`로 영업일을 확인한다. 409 본문의 `settlementRunId`·`businessDate`와 후보 조회도 그 회차의 ID·영업일을 돌려준다.

| 마감 실행의 상태 | 다른 작업의 응답 |
|---|---|
| 아직 `RUNNING`이고 lease가 남았다 | 409 `SETTLEMENT_JOB_RUNNING`(실행 충돌을 먼저 검사한다) |
| `FAILED`이거나 lease가 지났다 | 409 `SETTLEMENT_CLOSE_IN_PROGRESS` |

- **이어 가기(보통의 대응)**: 스케줄을 켰으면 주기가 이어 간다(실패하면 간격을 늘려 다시 시도한다). 꺼져 있거나 바로 끝내려면 같은 영업일로 `CLOSE_SETTLEMENT`를 다시 실행한다. 준비 때 고정한 대상과 정책으로 남은 것부터 처리한다. 죽은 실행이 `RUNNING`으로 남아 있으면 lease(`settlement.job.lease`)가 지날 때까지 409 `SETTLEMENT_JOB_RUNNING`이다.
- **포기**: 이어 갈 수 없거나 입력을 고쳐야 하면 포기한다. 스케줄을 켰으면 먼저 끈다(위 "마감 회차를 포기할 때"). 그 회차의 항목과 행을 지우고 `ABORTED`로 남기며, 그룹과 조정은 다음 회차의 후보로 돌아간다. 마감 실행의 lease가 남아 있으면 409 `SETTLEMENT_JOB_RUNNING`, `PREPARED`가 아닌 회차는 409 `SETTLEMENT_CLOSE_NOT_ABORTABLE`이다. `CLOSED` 회차는 되돌리거나 다시 열 수 없다.

```bash
curl -s -X POST http://localhost:8080/v1/ops/settlement/closes/1/abort \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"reason":"매입 결과를 다시 받아야 함"}'
```

#### 조정과 수동 종결

마감한 그룹의 차이는 조정으로 기록하고 그 조정을 근거로 이슈를 닫는다. 예: 예상 입금 206,850원으로 확정한 그룹에 206,750원만 들어와 `DEPOSIT_SHORT`(차이 −100)가 `OPEN`이 됐다.

```bash
# 조정 기록. amount는 0이 아닌 부호 있는 원 단위(long의 최솟값은 받지 않는다), externalAcquisitionId(구성 거래)는 선택이다
curl -s -X POST http://localhost:8080/v1/ops/settlement/adjustments \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d "{\"adjustmentRef\":\"ADJ-2026-12-23-1\",\"provider\":\"A\",\"payoutGroupId\":\"$PAYOUT_GROUP_ID\",\"amount\":-100,\"reason\":\"입금 100원 부족 확인\"}"

# 그 조정을 근거로 이슈를 종결한다. adjustmentRef는 생략할 수 있다
curl -s -X POST http://localhost:8080/v1/ops/settlement/issues/1/close \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"reason":"조정으로 처리","adjustmentRef":"ADJ-2026-12-23-1"}'

# 조정 목록. provider와 payoutGroupId는 함께 주거나 함께 생략한다. includedIn이 없으면 대기 중이다
curl -s -G http://localhost:8080/v1/ops/settlement/adjustments \
  --data-urlencode 'provider=A' --data-urlencode "payoutGroupId=$PAYOUT_GROUP_ID" \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

- 조정은 확정(`CLOSED`)한 그룹에만 기록한다. 처음이면 201, 같은 `adjustmentRef`를 같은 내용으로 다시 보내면 200, 내용이 다르면 409 `ADJUSTMENT_REF_CONFLICT`다. 바꾸거나 지울 수 없으므로 잘못 넣었으면 반대 부호의 조정을 더 기록한다. 그래서 반대 부호가 없는 `-9223372036854775808`은 400이다.
- 조정은 대사 판정과 이슈 상태를 바꾸지 않는다. 다음에 준비되는 마감 회차(영업일 무관)의 항목이 되고, 대상 항목과 그 회차의 해시는 그대로다.
- 수동 종결은 `OPEN` 이슈만 된다(409 `ISSUE_NOT_OPEN`). 대사가 실행 중이면 409 `SETTLEMENT_JOB_RUNNING`이다. 사유는 1~200자다. 종결 기록(사유, 조정, 실행자, 시각)은 이슈 조회의 `closures`에 남고 `GET /issues?status=CLOSED`로 거른다.
- 종결한 이슈는 조건이 사라져도 `CLOSED`로 남고, 다음 대사의 예상·실제 금액이 종결 때와 달라지면 다시 `OPEN`이 된다.

#### 수수료 정책 버전

```bash
curl -s -X POST http://localhost:8080/v1/ops/settlement/fee-policies \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim' \
  -H 'Content-Type: application/json' \
  -d '{"version":"2","effectiveFrom":"2027-01-01","rates":[{"provider":"A","feeRate":0.02},{"provider":"B","feeRate":0.02}],"reason":"계약 요율 변경"}'

curl -s http://localhost:8080/v1/ops/settlement/fee-policies \
  -H "X-Ops-Token: $PAYMENT_OPS_TOKEN" -H 'X-Operator-Id: op-kim'
```

- 매입 영업일이 `effectiveFrom` 이후인 그룹에 적용한다. 시작일이 같으면 나중에 등록한 버전이 이긴다.
- 버전 하나가 그 영업일의 요율 전부다. **설정된 결제사를 모두 넣는다.** 빠진 결제사의 그룹은 `NO_FEE_RULE`이 된다.
- `version`은 1~32자(대소문자 구분), 요율은 0 이상 1 미만의 소수 여섯 자리까지다. 버전과 요율은 바꾸거나 지울 수 없고, 잘못 넣었으면 새 버전을 등록한다. 같은 내용의 재전송은 200, 다르면 409 `FEE_POLICY_VERSION_CONFLICT`다.
- `effectiveFrom`은 과거여도 된다(소급). 마감된 그룹은 바뀌지 않고, 다음 대사가 그 시작일 이후의 미마감 그룹을 전부 다시 평가한다. 수수료가 달라지면 `FEE_MISMATCH`가 열린다. 그 대사 전에는 마감할 수 없다.
- Mock의 `mockpg.fee-rate`를 함께 바꾸지 않으면 정상 지급 예정에도 `FEE_MISMATCH`가 생긴다.

#### 해시 직접 검증

`CLOSED` 회차의 `snapshotHash`는 아래 텍스트의 UTF-8 바이트의 SHA-256(소문자 16진수)이다. 모든 줄은 LF로 끝난다.

```
PAYMENTLAB-SETTLEMENT-SNAPSHOT/1
RUN|{businessDate}|{revision}|{policyVersion}
G|{provider}|{payoutGroupId}|{expectedDate}|{payoutStatus}|{purchaseSum}|{refundSum}|{ourNet}|{feeRate}|{ourFee}|{payoutNet}|{payoutFee}|{payoutGross}|{expectedDeposit}|{closedIssueCount}
L|{externalAcquisitionId}|{requestId}|{kind}|{resultAmount}|{requestAmount}|{counted}|{exclusion}
A|{adjustmentRef}|{provider}|{payoutGroupId}|{externalAcquisitionId}|{amount}|{reason}
```

`G` 줄은 (`provider`, `payoutGroupId`)의 바이트 순이고 각 `G` 뒤에 그 그룹의 `L`이 `externalAcquisitionId` 순, 그 뒤에 `A`가 `adjustmentRef` 순이다. `feeRate`는 소수 여섯 자리, `counted`는 `1`·`0`, 빈 값은 빈 문자열, 문자열 안의 `\`·`|`·LF·CR은 `\\`·`\|`·`\n`·`\r`이다.

저장된 행에서 이 텍스트를 만드는 SQL이다. `snapshot.sql`로 저장하고 첫 줄의 회차 ID만 바꾼다.

```sql
SET @run = 1;
SELECT line FROM (
    SELECT 0 AS section, '' AS k1, '' AS k2, 0 AS sub, '' AS k3, 'PAYMENTLAB-SETTLEMENT-SNAPSHOT/1' AS line
    UNION ALL
    SELECT 1, '', '', 0, '', CONCAT_WS('|', 'RUN', business_date, revision,
        REPLACE(REPLACE(REPLACE(REPLACE(IFNULL(policy_version, ''), '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'))
    FROM settlement_run WHERE id = @run
    UNION ALL
    SELECT 2, provider, payout_group_id, 0, '', CONCAT_WS('|', 'G', provider,
        REPLACE(REPLACE(REPLACE(REPLACE(payout_group_id, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        expected_date, payout_status, purchase_sum, refund_sum, our_net, fee_rate, our_fee, payout_net, payout_fee,
        payout_gross, expected_deposit, closed_issue_count)
    FROM settlement_item WHERE run_id = @run AND kind = 'GROUP'
    UNION ALL
    SELECT 2, i.provider, i.payout_group_id, 1, l.external_acquisition_id, CONCAT_WS('|', 'L',
        REPLACE(REPLACE(REPLACE(REPLACE(l.external_acquisition_id, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        REPLACE(REPLACE(REPLACE(REPLACE(l.request_id, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        l.kind, l.result_amount, IFNULL(l.request_amount, ''), l.counted, IFNULL(l.exclusion, ''))
    FROM settlement_item i JOIN settlement_item_line l ON l.item_id = i.id WHERE i.run_id = @run
    UNION ALL
    SELECT 3, adjustment_ref, '', 0, '', CONCAT_WS('|', 'A',
        REPLACE(REPLACE(REPLACE(REPLACE(adjustment_ref, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        provider,
        REPLACE(REPLACE(REPLACE(REPLACE(payout_group_id, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        REPLACE(REPLACE(REPLACE(REPLACE(IFNULL(external_acquisition_id, ''), '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'),
        amount,
        REPLACE(REPLACE(REPLACE(REPLACE(reason, '\\', '\\\\'), '|', '\\|'), '\n', '\\n'), '\r', '\\r'))
    FROM settlement_item WHERE run_id = @run AND kind = 'ADJUSTMENT'
) AS snapshot
ORDER BY section, k1, k2, sub, k3;
```

```bash
# --raw가 없으면 mysql이 '\'를 한 번 더 바꿔 해시가 달라진다
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab --default-character-set=utf8mb4 -N --raw payment_lab \
  < snapshot.sql | shasum -a 256
```

### 이슈 유형과 대응

상태는 `WAITING`(기한 전이라 아직 불일치가 아니다), `OPEN`(불일치), `RESOLVED`(다시 평가하니 조건이 사라졌다), `CLOSED`(운영자가 수동으로 종결했다. 위 "조정과 수동 종결")다. 처리 구분 `AUTO`는 원천이 더 오거나 내부 상태가 확정되면 풀리는 것이 보통이고, `MANUAL`은 기다려도 풀리지 않는 것이 보통이라 조사해야 한다. 구분은 상태 전이에 영향을 주지 않는다.

`sourceRef`는 `AUTH:{결제사}:{승인 요청 ID}`, `CANCEL:{결제사}:{취소 요청 ID}`, `ENTRY:{원장 ID}`, `ACQREC:{결제사}:{외부 매입 ID}`, `PAYOUT:{결제사}:{지급 그룹 ID}`, `DEPOSIT:{계좌 참조}:{은행 거래 ID}`, `FILE:{파일 종류}:{결제사}:{영업일}`, `RESERVATION:{예약 ID}`, `SRC:{파일 종류}:...:{import_file ID}:{줄 번호}` 형식이다(값 안의 `%`·`:`는 `%25`·`%3A`).

| 유형 | 단계 | 처리 | 뜻 | 대응 |
|---|---|---|---|---|
| `INTERNAL_MISSING` | 승인 | `AUTO` | 결제사 기록은 있는데 내부에 확정 원장이 없다 | `detail`의 시도 상태를 본다. `SENDING`·`UNKNOWN`이면 복구 작업이 확정하기를 기다린다(격리됐는지 확인). `NOT_SENT`·`REJECTED`·`NO_ATTEMPT`면 결제사 원장과 대조한다. 앱에는 정정 기능이 없다 |
| `EXTERNAL_MISSING` | 승인 | `AUTO` | 내부 원장은 있는데 거래 내역에 없다 | 시도 생성일부터 원장 영업일까지의 거래 내역 파일이 적재됐는지 확인해 적재하고 대사한다. 파일이 다 있는데 없으면 결제사에 확인한다 |
| `NOT_ACQUIRED` | 매입 | `AUTO` | 매입 결과가 없다. 원장 영업일 + `acquisition-due-days`까지는 `WAITING`, 지나면 `OPEN`이다 | 청구 상태를 볼 API는 없으므로 ① 실행 기록의 `summary.unknown`(응답의 `counts.unknown`)과 `acquisition_request` 테이블의 `status`·`business_date`·`submitted_at`을 본다. ①④⑤를 다시 실행하되 ④의 날짜에 주의한다(아래 "`NOT_ACQUIRED` 재실행"). 그래도 없으면 결제사에 확인한다 |
| `SOURCE_FILE_MISSING` | 승인·매입·입금 | `AUTO` | 그 결제사·영업일의 파일이 적재되지 않았다 | ②③④ 중 해당 작업을 실행하거나 파일을 업로드하고 대사한다 |
| `DUPLICATE_EXTERNAL` | 승인 | `MANUAL` | 요청 ID 하나에 외부 거래 ID가 다른 기록이 둘 이상이다 | 결제사에 이중 승인·취소 여부를 확인한다 |
| `AMOUNT_MISMATCH` | 승인 | `MANUAL` | 승인·취소 금액이 다르다 | `expectedAmount`(내부)와 `actualAmount`(결제사)를 결제사 원장과 대조한다 |
| `EXTERNAL_ID_MISMATCH` | 승인 | `MANUAL` | 외부 거래 ID(취소는 원승인 ID 포함)가 다르다 | 결제사 원장에서 어느 거래인지 확인한다 |
| `ACQUISITION_REJECTED` | 매입 | `MANUAL` | 청구가 거절됐거나 매입 결과가 거절이다 | `detail`의 거절 코드(또는 `RESULT_REJECTED`)를 보고 결제사에 확인한다. `ALREADY_CANCELED`는 내부에서 **전액** 취소가 확정되면 다음 대사에서 풀린다(부분 취소만 있으면 남은 금액이 청구되지 않은 것이라 풀리지 않는다. 그 청구에 매입 결과가 있어도 풀리지 않는다). `REQUEST_ID_CONFLICT`는 요청 ID 충돌이다. 같은 요청 ID로 다른 내용이 접수돼 있으므로 결제사에 그 요청 ID의 접수 내역을 확인한다 |
| `UNEXPECTED_ACQUISITION` | 매입 | `MANUAL` | 청구하지 않은(또는 보내기 전이거나 거절·상쇄된) 건의 매입 결과가 왔다 | 매입 결과 파일과 결제사 원장을 대조한다 |
| `ACQUISITION_KIND_MISMATCH` | 매입 | `MANUAL` | 매입·환불 종류가 청구와 다르다 | 결제사에 확인한다 |
| `ACQUISITION_ORIGINAL_MISMATCH` | 매입 | `MANUAL` | 결과의 원승인이 청구와 다르다. 다른 쪽이 같은 요청 ID로 접수한 매입일 수 있다. 금액·지연은 비교하지 않는다 | 결제사에 그 요청 ID의 접수 내역을 확인한다. 청구가 `REJECTED`로 확정된 뒤에도 이 이슈는 `OPEN`으로 남는다(확정된 청구의 결과는 존재 여부 유형만 평가한다) |
| `ACQUISITION_AMOUNT_MISMATCH` | 매입 | `MANUAL` | 매입 금액이 청구와 다르다 | 금액 차이(`difference`)를 결제사 원장과 대조한다 |
| `ACQUISITION_LATE` | 매입 | `MANUAL` | 매입 영업일이 원장 영업일보다 늦다 | 지연 원인(청구 전송을 거름·전송 실패·결제사 지연)을 확인한다 |
| `DUPLICATE_ACQUISITION` | 매입 | `MANUAL` | 청구 하나에 매입 결과가 둘 이상이다 | 결제사에 이중 매입 여부를 확인한다 |
| `ORPHAN_POINT_RESERVATION` | 내부 | `MANUAL` | POINT Leg는 `FAILED`인데 예약이 `HELD`다 | 위 "포인트 이상 예약 대조"를 따른다 |
| `SOURCE_CONFLICT` | 승인·매입·입금 | `MANUAL` | 같은 식별자의 원천 행이 다른 내용으로 다시 왔다. 처음 값은 그대로다 | `sourceRef`의 파일·줄 번호의 행을 처음 적재한 기록과 대조한다. 대사가 다시 평가하지 않아 수동 종결할 때까지 `OPEN`이고, 종결하면 닫힌 채다 |

**`NOT_ACQUIRED` 재실행**: 매입 결과는 매입 영업일의 파일에 있다. 제때 보낸 청구의 매입 영업일은 원장 영업일이지만, 늦게 접수됐으면 청구의 `business_date`, "처음 접수한 날 − 1일", "Mock이 마지막으로 닫은 영업일 + 1일" 중 가장 늦은 날이다. 일별 날짜의 ④는 D와 D−1만 받으므로, 지난 건은 청구의 `business_date`부터 마지막으로 보낸 날(`submitted_at`, UTC이므로 한국 시간으로 환산)까지의 끝난 영업일을 `businessDate`로 지정해 ④를 다시 실행한 뒤 ⑤를 실행한다. 결제사가 매입 자체를 늦추면 매입 영업일이 이 범위보다 뒤일 수 있으므로, 그때는 그 뒤 날짜의 ④도 확인한다.

### 입금 단계 이슈와 대응

`stage = DEPOSIT`이다. 지급 그룹마다 지급 대상액(우리 순매입액 = 지급 순액 + 수수료), 수수료, 입금액을 따로 비교한다. 다만 최종본이 없으면 `PAYOUT_GROSS_MISMATCH`·`FEE_MISMATCH`를, 지급 대상액이 다르면 `FEE_MISMATCH`를 평가하지 않으며, 이때 이미 열린 이슈는 그대로 남는다(남아 있는 값이 지금의 계산이 아닐 수 있다). `difference`는 "실제 − 예상"이다. 예를 들어 순매입 210,000원이면 수수료 3,150원, 예상 입금 206,850원이고, 206,750원이 입금되면 예정일까지 `DEPOSIT_SHORT` `WAITING`, 다음 날부터 `OPEN`(차이 −100)이다.

| 유형 | 처리 | 뜻 (예상 / 실제) | 대응 |
|---|---|---|---|
| `PAYOUT_MISSING` | `AUTO` | 매입 결과가 가리키는 그룹의 지급 예정이 없다. 가장 이른 매입 영업일 + `pending-due-days`까지, 지급 예정 파일이 아직 안 온 동안은 `WAITING`이다 | 위 "지급 예정 내려받기가 여러 날 실패했을 때"를 따른다. 파일이 다 있는데 없으면 결제사에 확인한다 |
| `PAYOUT_UNVERIFIED` | `AUTO` | 매입 결과 최종본이 없어 지급 대상액·수수료를 검증하지 못한다. 같은 기한 뒤에는 `OPEN`이다 | 그 매입 영업일의 `IMPORT_PAYOUTS`(닫기) 뒤에 `IMPORT_ACQUISITIONS`를 실행하고 대사한다 |
| `PAYOUT_GROSS_MISMATCH` | `MANUAL` | 우리 순매입액과 결제사 지급 대상액(순액 + 수수료)이 다르다 | 지급 그룹 상세의 구성 거래와 빠진 사유를 보고 결제사와 대조한다 |
| `FEE_MISMATCH` | `MANUAL` | 수수료가 다르다(우리 계산 / 결제사). `detail`에 정책 버전과 요율, 요율이 없으면 `NO_FEE_RULE` | 적용 요율을 결제사 계약과 대조한다 |
| `NEGATIVE_PAYOUT` | `MANUAL` | 지급 순액이 음수다(환불이 매입보다 많다) | 상계 처리는 앱에 없다. 결제사와 확인한다 |
| `PAYOUT_HELD` | `MANUAL` | 결제사가 지급을 보류했다 | 결제사에 보류 사유를 확인한다 |
| `NOT_DEPOSITED` | `AUTO` | 입금이 없다(예상 입금액 / 0). 지급 예정일까지 `WAITING`이다 | 입금 파일을 업로드했는지 확인하고, 없으면 은행·결제사에 확인한다 |
| `DEPOSIT_SHORT` | `AUTO` | 입금이 모자란다. 지급 예정일까지 `WAITING`이다 | 나머지 입금 파일을 확인하고, 없으면 결제사에 확인한다 |
| `DEPOSIT_OVER` | `MANUAL` | 입금이 예상보다 많다. 보류나 순액 0 이하 지급에 들어온 입금도 여기다 | 중복 입금인지 은행·결제사와 확인한다 |
| `UNMATCHED_DEPOSIT` | `AUTO` | `payoutRef`가 가리키는 지급 예정이 없다(형식이 다른 경우 포함) | 지급 예정을 적재하면 풀린다. 참조가 잘못됐으면 은행에 확인한다 |

합산이 `long`을 넘으면 `detail`에 `AMOUNT_OVERFLOW`를 적고 구하지 못한 금액을 비운다.

### 원천 파일 형식

UTF-8(BOM 없음) CSV, 줄바꿈 `\n`, 구분자 쉼표, RFC 4180 인용. 머리행, 컬럼 이름 행, 데이터 행, 꼬리행 순이다. 머리행은 `HEADER,{type},{source},{businessDate},{FINAL|PARTIAL}` 다섯 항목이고 `PARTIAL`은 매입 결과 파일만 가능하다. 시각은 UTC ISO-8601, 날짜는 `YYYY-MM-DD`다. 데이터 행이 없는 파일도 유효하다.

```
HEADER,TRANSACTIONS,A,2026-12-23,FINAL
kind,extTxId,merchantRequestId,originalExtTxId,amount,occurredAt
AUTH,A-tx-1,req-1,,80000,2026-12-23T01:00:00Z
CANCEL,A-tx-2,req-2,A-tx-1,80000,2026-12-23T02:00:00Z
TRAILER,2,160000
```

```
HEADER,ACQUISITIONS,A,2026-12-23,FINAL
externalAcquisitionId,requestId,kind,originalExtTxId,amount,status,rejectCode,acquiredAt,acquisitionDate,payoutGroupId
A-ACQ-1,ACQ-1,PURCHASE,A-tx-1,210000,ACQUIRED,,2026-12-24T01:00:00Z,2026-12-23,A-PG-1
TRAILER,1,210000
```

```
HEADER,PAYOUTS,A,2026-12-23,FINAL
payoutGroupId,merchantId,expectedDate,netAmount,feeAmount,currency,status
A-PG-1,M001,2026-12-25,206850,3150,KRW,SCHEDULED
TRAILER,1,206850
```

```
HEADER,DEPOSITS,BANK-001,2026-12-25,FINAL
bankTransactionId,payoutRef,actualDate,amount
BANK-TX-1,A:A-PG-1,2026-12-25,206750
TRAILER,1,206750
```

- 꼬리행은 `TRAILER,{데이터 행 수},{금액 합계}`다. 합계는 `amount`의 합이고, 지급 예정은 `netAmount`의 합이다(음수 가능).
- 거래 내역·매입 결과의 금액과 입금액은 양의 정수다. `netAmount`는 음수도 되고(`-0`과 앞자리 0은 거부), `feeAmount`는 0 이상이다.
- `originalExtTxId`는 거래 내역에서는 `CANCEL` 행에만, 매입 결과에서는 모든 행에 있다. `rejectCode`는 `REJECTED` 행에만, `payoutGroupId`는 매입 결과의 `ACQUIRED` 행에만 있다.
- 지급 예정의 `merchantId`는 `settlement.merchant-id`와 같아야 하고 `currency`는 `KRW`, `status`는 `SCHEDULED` 또는 `HELD`다. 가맹점이 다르면 `MERCHANT_MISMATCH`, 통화가 다르면 `UNSUPPORTED_CURRENCY`로 파일 전체를 거부한다.
- 입금의 `actualDate`는 머리행 날짜와 같아야 한다. `payoutRef`의 약속된 형식은 `{결제사}:{지급 그룹 ID}`(값 안의 `%`·`:`는 `%25`·`%3A`)이고 형식은 검증하지 않는다.
- 거래 내역의 `occurredAt`은 머리행 영업일의 구간 안이어야 하고, 매입 결과의 `acquisitionDate`는 머리행 영업일과 같아야 한다. 두 시각 필드(`occurredAt`, `acquiredAt`) 모두 시는 00\~23, 분·초는 00\~59이고(24:00:00과 `:60`은 거부한다), `1582-10-15T00:00:00Z`보다 이르면 거부한다.
- 같은 내용의 파일을 다시 넣으면 아무것도 늘지 않고 이전 결과를 돌려준다. 거부한 파일을 다시 넣으면 같은 사유로 거부한다(지금의 규칙으로 다시 판정하려면 재검증한다). 같은 식별자(지급 그룹 ID, 은행 거래 ID)가 다른 내용으로 오면 처음 값을 두고 `SOURCE_CONFLICT`를 만든다.

### 영업일과 시계 전제

영업일 D는 한국 시간 `[D 00:00, D+1 00:00)`이다. **앱의 `settlement.business-zone`과 Mock의 `mockpg.business-zone`(환경 변수 `MOCKPG_BUSINESS_ZONE`)을 같게 두고, 앱과 Mock의 시계를 맞춘다.** 어긋나면 파일이 영업일 검증에서 거부되거나 승인 대사에 거짓 누락이 생긴다. Mock은 자기 시계로 끝나지 않은 영업일의 파일 요청을 409로 거절한다(앱에서는 502).

**Mock의 `mockpg.fee-rate`와 앱의 수수료 정책 요율(`settlement_fee_rule`, 시드 `0.015000`)은 같아야 한다.** 다르면 정상 지급 예정에도 `FEE_MISMATCH`가 생긴다. 요율은 수수료 정책 버전을 등록해 바꾼다(위 "수수료 정책 버전").

### 정산 설정

| 설정 | 기본값 | 의미 |
|---|---|---|
| `settlement.business-zone` | `Asia/Seoul` | 영업일 시간대 |
| `settlement.merchant-id` | `M001` | 청구에 넣는 가맹점 ID. 지급 예정 행의 검증에도 쓴다. 지급 예정 파일이 `LOADING`인 채로 바꾸면 그 결제사의 적재가 막힌다. 설정을 되돌리거나 고쳐 다시 띄운 뒤 그 `LOADING` 파일을 재검증하면 풀린다. `MERCHANT_MISMATCH`로 `REJECTED`가 된 파일은 설정을 고친 뒤에도 다시 받거나 업로드해서는 같은 바이트면 거부된다(닫힌 영업일의 지급 예정은 늘 같은 바이트다). 설정을 고쳐 다시 띄운 뒤 그 파일을 재검증하면 적재된다(위 "원천 파일 조회와 재검증") |
| `settlement.bank-account-ref` | `BANK-001` | 입금 파일을 받는 단일 계좌 참조(영문·숫자·`-`·`_` 1~32자). 실행 기록의 `scope`와 실패 로그에 남으므로 실제 계좌번호가 아닌 별칭을 쓴다 |
| `settlement.acquisition-due-days` | `1` | 매입 기한(원장 영업일 + N일) |
| `settlement.pending-due-days` | `1` | 내부 미확정, 원천 파일 미도착, `PAYOUT_MISSING`·`PAYOUT_UNVERIFIED`의 대기 기한. 입금의 기한은 지급 예정일이다 |
| `settlement.import.chunk-size` | `500` | 적재 트랜잭션당 행 수 |
| `settlement.import.max-file-bytes` | `20MB` | 파일 크기 상한 |
| `settlement.job.lease` | `10m` | 실행 lease |
| `settlement.reconcile.chunk-size` | `500` | 대사가 한 트랜잭션으로 이슈를 쓰는 단위 수(승인·매입 단계). 1 이상. 커밋 단위와 한 번에 판정할 대상 수를 정한다. 500보다 크게 줘도 거래와 기존 이슈의 묶음 조회는 최대 500건씩 나누고, 이슈의 저장과 변경은 이 값과 관계없이 건별이다. 판정에는 영향이 없다 |
| `settlement.job.async-threads` | `2` | 비동기 실행기의 스레드 수. 1 이상 |
| `settlement.submit.halt-after-unresponsive` | `5` | ①을 멈추는 연속 무응답 건수. 1 이상. 응답 없는 청구가 이 건수 이상 계속 남으면 ①이 매번 `FAILED`라 그 결제사의 ③이 날마다 기한(`settlement.schedule.submit-wait`)까지 밀린다. 그 건수보다 이 값을 크게 올려 다시 띄우면 ①이 성공으로 끝난다 |
| `settlement.schedule.enabled` | `false` | 일별 체인 스케줄 사용 여부 |
| `settlement.schedule.start-date` | 없음 | 스케줄이 여는 첫 영업일. 켜면 필수다 |
| `settlement.schedule.poll-interval` | `1m` | 주기의 간격(앞 주기가 끝난 뒤부터). 양수 |
| `settlement.schedule.start-delay` | `10m` | 영업일이 끝난 뒤 그 영업일의 행을 열기까지. 0 이상. 결제 트랜잭션이 커밋되는 데 걸리는 최대 시간보다 길게 둔다. 인스턴스가 여럿이면 결제 인스턴스와 스케줄 인스턴스 사이의 시계 차이도 여기에 포함해야 한다. 0이나 아주 짧은 값은 자정을 걸친 결제의 원장을 ①이 놓쳐 늦은 매입을 만들 수 있다 |
| `settlement.schedule.submit-wait` | `24h` | ①을 기다리는 기한. `start-delay`보다 길고 `lookback-days`일 이하 |
| `settlement.schedule.lookback-days` | `7` | 따라잡기 상한. 1 이상. 일광절약시간이 있는 `business-zone`에서는 `submit-wait`를 `lookback-days`일보다 1시간 넘게 짧게 둔다 |
| `settlement.schedule.retry-min` / `retry-max` | `1m` / `1h` | 다시 보는 간격. 양수이고 `retry-min ≤ retry-max` |
| `settlement.schedule.lease` | `10m` | 주기 lease. 양수 |
| `settlement.close.chunk-size` | `1` | 마감 청크 트랜잭션 하나가 처리하는 대상 수. 1 이상이고 아니면 기동에 실패한다. 결과(해시)에는 영향이 없다 |
| `settlement.gateway.connect-timeout` | `300ms` | 청구 전송·파일 내려받기 연결 timeout(기본은 승인용 기본값과 같다) |
| `settlement.gateway.read-timeout` | `2s` | 응답 timeout. 파일 본문 읽기에도 걸리므로 큰 파일에서는 늘려야 할 수 있다 |

설정 값이 범위를 벗어나면 기동에 실패한다.

Mock 쪽 설정은 `mockpg.payout-delay-days`(기본 `2`, 지급 예정일 = 매입 영업일 + N일)와 `mockpg.fee-rate`(기본 `0.015`)다.

청구 전송과 파일 내려받기는 승인용 Circuit Breaker·Bulkhead를 거치지 않고 POST를 자동으로 다시 보내지 않는다.

## 테스트 전용 기능

Mock의 장애 주입(`/admin/cancellation-faults`: `DELAY_AFTER_SAVE`, `REJECT`, `HOLD`, `DROP_BEFORE_SAVE`)과 `HOLD`로 멈춘 요청을 확정하는 release는 **테스트 전용이며 기본은 꺼져 있다**(404). `MOCKPG_ADMIN_FAULT_INJECTION_ENABLED=true`로만 켜고 docker-compose나 운영 환경에서는 켜지 않는다. 앱의 운영 API와 무관한 Mock 쪽 기능이다.

매입 장애 주입 `/admin/acquisition-faults`(`DELAY_RESPONSE`, `DROP`, `REJECT`, `DELAY`)도 같은 설정으로만 열린다. 파일 내용을 바꾸는 장애는 Mock에 없다(테스트가 파일을 고쳐 업로드한다).

## Mock 관리 API 설정

`POST /admin/reset`(승인·미처리 기록, 취소 기록, 매입 기록, 지급 그룹과 닫힌 영업일, 취소·매입 장애 예약 전체 삭제)과 `PUT/DELETE /admin/clock`(시계 조정)은 기본적으로 꺼져 있어 404를 반환한다. 테스트 환경에서만 `MOCKPG_ADMIN_RESET_ENABLED=true`, `MOCKPG_ADMIN_CLOCK_CONTROL_ENABLED=true`로 켠다. docker-compose에서는 켜지 않는다. `GET /admin/stats`는 준비 확인용으로 항상 열려 있다.

종료:

```bash
docker compose down        # 데이터까지 지우려면 -v
```
