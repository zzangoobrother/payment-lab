# payment-lab

카드·포인트 결제의 승인, 취소, 정산을 구현한 개인 프로젝트다. 공개 자료를 참고한 개인 설계이며 특정 회사의 시스템이 아니다. 결제사는 이 저장소의 Mock이다. Java 21, Spring Boot, MySQL로 만들었다.

**결제사 응답이 사라져도 이중 승인 없이 확정한다.** 확정한 결제와 취소는 주문 서비스가 멈춰 있었어도 나중에 주문에 반영한다.

## 푸는 문제

결제사는 승인했는데 응답이 사라지면, 앱은 결과를 모른다.

- 다시 승인하면 이중 결제가 될 수 있다.
- 실패로 처리하면 돈만 빠진 결제가 될 수 있다.

## 해법

- 결제사를 부르기 전에 "보내는 중"이라는 기록을 DB에 커밋한다. 호출은 트랜잭션 밖에서 한다.
- 응답이 없으면 실패가 아니라 `UNKNOWN`으로 둔다.
- 복구 작업이 같은 요청 ID로 결제사에 **조회만** 해서 확정한다. 승인을 다시 보내지 않는다.

**결과:** 초당 20건이 들어오는 중에 결제사 한 곳의 응답이 5분 동안 사라지는 장애를 걸었다. 장애를 푸는 순간 미확정이던 56건 가운데 1분 안에 확정된 비율은 32.1%(18건, 개선 전 1회)에서 100%(3회 모두)가 됐다. 결제·복구 측정 46회에서 중복 승인과 원장 불일치는 0건이었다. 개발용 노트북의 값이며 운영 성능이 아니다([측정 결과](docs/performance/phase5d-payment-load-recovery.md)).

## 구성

```mermaid
flowchart LR
    client["호출자<br/>온라인·POS"] --> api
    subgraph app["결제 앱"]
        api["결제 API"]
        recovery["복구 루프"]
        settle["정산 작업"]
        sender["이벤트 전송 작업"]
    end
    order["주문 서비스"]
    odb[("주문 스키마")]
    subgraph pg["Mock 결제사"]
        a["A"]
        b["B"]
    end
    db[("MySQL")]
    api --> db
    recovery --> db
    settle --> db
    api -->|"승인·취소"| pg
    recovery -->|"조회·보상 취소"| pg
    settle -->|"청구·파일"| pg
    order -->|"주문 등록"| api
    sender --> db
    sender -->|"결제·취소 이벤트"| order
    order --> odb
```

결제 DB와 주문 스키마는 개발용 구성에서 MySQL 한 서버에 있다.

## 응답이 사라진 결제가 확정되기까지

```mermaid
sequenceDiagram
    participant C as 호출자
    participant A as 결제 API
    participant D as MySQL
    participant P as Mock 결제사
    participant R as 복구 루프
    C->>A: 결제 요청
    A->>D: TX1 승인 시도 SENDING 커밋
    A->>P: 승인 요청 (트랜잭션 밖)
    Note over P: 승인을 저장한다
    P--xA: 응답 없음
    A->>D: TX2 UNKNOWN
    A-->>C: 202 UNKNOWN
    R->>P: 같은 요청 ID로 조회
    P-->>R: APPROVED
    R->>D: PAID, 승인 원장 1건
    C->>A: 결제 조회
    A-->>C: 200 PAID
```

TX1, TX2는 결제사 호출 앞뒤의 DB 트랜잭션이다.

## 결과

**아래는 개발용 노트북 한 대의 값이며 운영 성능이 아니다.** 장애는 결제사 A 한 곳에만 걸었다. 비율의 대상은 장애를 푸는 순간 미확정이던 A의 승인 시도다(회차마다 56건). 그 뒤에 들어온 결제와 B의 승인은 넣지 않는다. "1분 안에 확정"은 그 가운데 결제사에 결과가 있는 거래만 센 비율이고, 장애를 푼 시각과 결제사가 결과를 기록한 시각 중 늦은 쪽부터 잰다. 전체 정지에서는 56건 중 13~14건이 결제사에 기록이 없어 이 비율에서 빠졌고, 유효 기한(5분) 뒤에 미처리로 확정됐다.

| 확인한 것 | 결과 | 근거 |
|---|---|---|
| A의 5분 응답 유실, 푸는 순간 미확정 56건 중 1분 안에 확정 (20 TPS 유입) | 32.1%(개선 전 1회) → 100%(3회) | [5d](docs/performance/phase5d-payment-load-recovery.md#복구-개선-전과-후-응답-유실-20-tps가-계속-들어옴) |
| A의 전체 정지 5분. 미확정 56건 중 결과가 있는 42~43건의 1분 안 확정 | 97.7%, 97.7%, 100% (목표 95%, 여유가 작다) | [5d](docs/performance/phase5d-payment-load-recovery.md#전체-정지-5분과-기록-없는-거래-20-tps가-계속-들어옴) |
| 100 TPS 정상 결제 p95 (카드, Mock 지연 100ms) | 3회 중앙값 126.4ms (목표 500ms) | [5d](docs/performance/phase5d-payment-load-recovery.md#정상-부하) |
| 정산 10만 건의 원천 파일 적재, 대사, 마감 | 3회 중앙값 56.06초 (목표 600초). 그 앞의 매입 청구 생성·전송은 따로 829.85초(1회) | [5c](docs/performance/phase5c-settlement-batch.md#개선-전후-정상-10만-건) |
| 중복 승인·원장 불일치 | 결제·복구 측정 46회 모두 0건 | [5d](docs/performance/phase5d-payment-load-recovery.md#결론) |
| 결제사 응답 300ms, 온라인 초당 150건에 매장 5건. 매장 몫 4를 남겼을 때 매장의 한도 실패(각 3회 합) | 486/1,802건 → 0/1,801건. 대가로 온라인 `PAID` 16.8% 감소. **설정은 기본 꺼짐** | [6a](docs/performance/phase6a-channel-isolation.md#2단계-전후-비교) |

매장 몫을 기본으로 켜지 않은 까닭은, 지연 100ms·온라인 초당 200건에서 끔은 모두 승인됐지만 켬은 온라인 15건이 한도 때문에 실패했기 때문이다([ADR 0011](docs/adr/0011-reserve-slots-for-pos.md)).

### 부분 취소

결제할 때 품목별 카드·포인트 부담액을 확정해 저장하고, 고른 품목만 취소한다. 한 결제에서 진행 중인 취소는 하나다([ADR 0012](docs/adr/0012-one-cancel-at-a-time.md)). 아래도 개발용 노트북 한 대와 Mock 결제사의 결과다([6b 측정 결과](docs/performance/phase6b-partial-cancel.md)).

| 확인한 것 | 결과 |
|---|---|
| 품목 900개를 취소하는 도중 앱을 `SIGKILL`(결제 300건, 동시 10, 3회) | 품목마다 완료된 취소 정확히 1건. 초과 취소, 금액 불일치, 포인트 중복 복원 0건. 결제사에 닿기 전에 죽은 취소는 생기지 않아 그 경로는 이 실험으로 확인하지 않았다 |
| 매입 전 부분 취소의 정산(자동 테스트, 카드 65,000원 중 26,000원 취소) | 고치기 전에는 매입과 환불이 상계돼 남은 39,000원이 청구되지 않았다. 고친 뒤 매입 65,000원과 환불 26,000원이 접수된다 |
| 전액 취소만 있는 기존 정산(바꾸기 전과 뒤) | 4,000건 결과 차이 0. 10만 건 ②~⑥ 중앙값 53.25초 → 53.39초(차이는 확인되지 않았다) |

## 주문에 결제 결과 전달

주문 서비스(`order-service`)는 별도 프로세스와 스키마다. 결제할 주문을 결제 앱에 미리 등록한다. 결제 앱은 결제 완료와 취소 완료를 같은 트랜잭션에 이벤트로 저장(Outbox)하고 HTTP로 보낸다. 받는 쪽은 같은 이벤트를 한 번만 반영한다([ADR 0013](docs/adr/0013-outbox-http-delivery.md)).

아래는 앱을 띄운 뒤의 흐름이다(띄우는 법과 비밀값은 [운영 안내](docs/operations.md#로컬-실행)).

```bash
# 1. 주문 만들기 (201, PAYMENT_PENDING, registered: true)
curl -i -X PUT http://localhost:8070/v1/orders/ONLINE/O-5001 \
  -H "X-Client-Token: $ORDER_CLIENT_TOKEN" -H 'Content-Type: application/json' \
  -d '{"memberId":1,"amount":85000,"couponDiscount":5000,"items":[{"itemRef":"A","listAmount":60000,"productDiscount":6000},{"itemRef":"B","listAmount":40000,"productDiscount":4000}]}'

# 2. 결제 (201, PAID)
curl -i -X POST http://localhost:8080/v1/payments \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: readme-pay-1' \
  -d '{"orderRef":"O-5001","channel":"ONLINE","legs":[{"method":"CARD","amount":85000}],"authToken":"mock-approve"}'

# 3. 품목 B만 취소 (200, canceledAmount 34000). PAYMENT_ID는 2의 응답의 paymentId
curl -i -X POST http://localhost:8080/v1/payments/$PAYMENT_ID/cancel \
  -H "X-Client-Token: $PAYMENT_ONLINE_TOKEN" -H 'X-Member-Id: 1' \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: readme-cancel-1' \
  -d '{"itemRefs":["B"]}'

# 4. 주문 조회
curl -i http://localhost:8070/v1/orders/ONLINE/O-5001 -H "X-Client-Token: $ORDER_CLIENT_TOKEN"
```

전송에는 잠깐 걸리므로 4는 1~2초 뒤에 부른다. 바로 부르면 아직 앞 상태일 수 있다. 빈 DB에서의 4의 응답이다.

```json
{"channel":"ONLINE","orderRef":"O-5001","memberId":1,"amount":85000,"couponDiscount":5000,
 "status":"PARTIALLY_CANCELED","paymentId":1,"canceledAmount":34000,"registered":true,
 "items":[{"itemRef":"A","listAmount":60000,"productDiscount":6000,"canceled":false},
          {"itemRef":"B","listAmount":40000,"productDiscount":4000,"canceled":true}]}
```

**아래는 개발용 노트북 한 대, MySQL 한 대, Mock 결제사의 값이며 운영 성능이 아니다.** 직접 전송은 비교하려고 만든 "커밋 직후 한 번 보내기"다([6c 측정 결과](docs/performance/phase6c-order-outbox.md)).

| 확인한 것(각 3회) | 직접 전송 | Outbox |
|---|---|---|
| 취소 도중 결제 앱 `SIGKILL`, 확정 사실 1,200건 중 주문에 반영되지 않은 것 | 0건 | 0건(중복 반영도 0) |
| 주문 서비스 30초 중단, 반영되지 않은 결제 | 3,175~3,186건(약 21%) | 0건 |

- 강제 종료에서는 직접 전송도 잃지 않았다. 커밋과 전송 사이가 아주 짧아 걸리지 않은 것으로 본다(추정). 차이는 받는 쪽이 멈췄을 때 드러났다.
- 빠뜨리지 않을 뿐 늦어진다. 저장부터 주문 반영까지 p95가 평소 0.32~0.36초, 30초 중단을 낀 실험에서는 약 32초였다.
- **비용:** 초당 100건에서 결제 p95 133.8ms → 148.4ms(1.11배), p99 280.1ms → 371.1ms, 결제당 커넥션 3.05번 → 4.65번. Outbox 회차에는 같은 컴퓨터에 주문 서비스가 함께 떠 있다.

자동 테스트 2,478건(앱 2,211건, Mock 163건, 주문 서비스 104건)은 커밋 `aa109e3`의 내용으로 한 전체 실행에서 실패 0이다. 무엇을 어떤 테스트로 확인했는지는 [테스트 리포트](docs/test-report.md)에 있다.

## 시연

Docker, JDK 21, Python 3.9 이상이 필요하다. 저장소 루트에서 실행한다.

```bash
python3 demo/demo.py
```

jar를 만들고, MySQL·Mock 결제사 A·B·앱을 띄우고, 세 장면을 돌린 뒤 정리한다. 스크립트가 승인 건수, 원장 건수, 결제사로 나간 승인 요청 횟수를 직접 검사하고, 틀리면 0이 아닌 코드로 끝난다. 호스트에는 `127.0.0.1:28080` 하나만 연다. `--keep`을 주면 컨테이너를 남긴다. 남긴 것은 다음 실행이 지운다.

macOS에서 확인했다. Windows는 지원하지 않는다(파이썬의 POSIX 전용 기능과 `./gradlew`를 쓴다).

```
[1] 정상 결제
    POST /v1/payments     201 PAID
    승인 시도 1건, 결제사 승인 1건, 승인 원장 1건 (결제사 전체 승인 1건)   확인
    승인 요청 1번

[2] 응답이 사라진 결제
    POST /v1/payments     202 UNKNOWN   (2.1초, 앱은 결과를 모른다)
    결제사 DB             승인 1건      (결제사는 이미 승인했다)
    ... 복구 작업이 결제사에 조회
    GET /v1/payments/…    200 PAID      (6.2초 뒤)
    승인 시도 1건, 결제사 승인 1건, 승인 원장 1건 (결제사 전체 승인 2건)   확인
    승인 요청 1번, 조회 1번   (다시 승인하지 않았다)

[3] 같은 요청 재전송
    POST /v1/payments     200 PAID      (같은 paymentId)
    승인 시도 1건, 결제사 승인 1건, 승인 원장 1건 (결제사 전체 승인 2건)   확인
    승인 요청 1번 그대로   (다시 승인하지 않았다)

모든 검사를 통과했습니다
```

앞뒤의 진행 안내 줄은 뺀 출력이다. 시간은 실행마다 다르다. 새로 clone한 폴더에서 전체가 37.6초에 끝났다. 이미지와 Gradle 의존성 캐시가 있던 상태였고, 캐시가 없는 첫 실행은 확인하지 않았다.

## 구현한 범위

| 영역 | 내용 |
|---|---|
| 결제 | 카드, 카드+포인트, 포인트 단독. 전액 취소와 품목별 부분 취소(금액 확정본). 멱등 키, 주문 중복 차단, 호출자별 소유권 |
| 복구 | 미확정 승인·취소를 조회로 확정, 반복 실패 작업의 격리와 운영자 재시도 |
| 라우팅 | 결제사별 Circuit Breaker·Bulkhead, 보내지 않은 것이 확실할 때만 다른 결제사로 우회, 승인 한도의 매장 몫 예약(설정, 기본 꺼짐) |
| 포인트 | 적립, 예약, 사용, 복원, 확정할 수 없을 때 카드 보상 취소 |
| 정산 | 매입 청구, 원천 파일 적재, 승인·매입·입금 대사, 영업일 마감, 조정 |
| 주문 | 주문 서비스, 결제할 주문의 등록, Outbox와 HTTP 전송, 격리된 이벤트 재전송 |
| 운영 | 운영 API, Prometheus 지표, Grafana 대시보드, 알림 규칙 |

띄우는 법, API 호출 예, 장애 대응은 [운영 안내](docs/operations.md)에 있다.

## 한계

- 결제사는 Mock이고 모든 측정은 노트북 한 대의 값이다. 앱을 여러 대 띄운 상태는 재지 않았다.
- 이중 승인 방지는 결제사의 조회 API와 유효 기한 계약에 기댄다. 결제사의 승인 기록이 유실되면 이중 승인이 될 수 있다([ADR 0002](docs/adr/0002-inquire-instead-of-reauthorize.md)).
- 보냈는지 확실하지 않은데 결제사에 기록이 없는 결제는, 유효 기한(5분)이 지난 뒤의 조회에서 확정된다. 측정에서는 300.5\~556.5초(약 5분\~9분 17초)가 걸렸다. 그동안 같은 주문의 새 결제는 거절된다. 연결 실패처럼 보내지 않은 것이 확실하면 이렇게 기다리지 않는다.
- 전체 정지 5분은 여유가 작다. 회차마다 3건이 늦게 확정됐고, 셋 다 1분을 넘으면 93%(40/43)로 목표에 못 미친다(계산).
- 회로가 열리지 않는 부분 장애에서는 미확정이 쌓여 1분을 넘을 수 있다.
- 주문 서비스는 주문 만들기·등록·조회·결제 결과 반영만 한다. 재고, 배송, 취소·만료는 없다. 그래서 **주문이 먼저 취소되거나 만료된 뒤 결제가 완료되는 경우를 다루지 않는다.** 품목 가격은 등록한 값을 믿고, 등록한 주문은 바꿀 수 없다.
- 주문 상태는 결제보다 늦게 바뀐다. 주문을 만들 때는 결제 앱이 떠 있어야 한다.
- 결제 요청에는 등록 식별자가 없다. SQL로 넣은 기존 주문과 번호가 겹치면 그 기존 주문이 결제된다.
- 앞 이벤트가 격리되면 같은 결제의 뒤 이벤트는 운영자가 풀 때까지 기다린다. 전송 작업은 결제와 커넥션 풀을 함께 쓴다. 보낸 이벤트는 지우지 않는다.
- 주문 DB를 예전 시점으로 되돌리면 자동으로 맞춰지지 않는다. 대조 SQL로 찾아 다시 보내며, 주문 행까지 사라진 주문은 되살리지 못한다.
- V16을 적용한 뒤 이전 버전으로 되돌리면 이벤트가 조용히 빠진다.
- 두 스키마가 한 MySQL 서버에 있어 DB 장애는 나뉘지 않는다.
- 부분 취소는 품목 한 줄이 단위이고, 앞 취소의 결과를 모르는 동안 같은 결제의 다음 취소는 409다. 매입 전에 카드 승인액의 일부를 취소하면 청구를 두 번 이상 실행해야 환불이 제때 나간다.
- 처리량은 지연 100ms에서 온라인 초당 200건까지 모두 승인되는 것을 확인했고, 초당 300건을 걸자 약 250건만 처리하며 DB 커넥션 풀(10개)이 먼저 막혔다(무효 회차라 병목의 근거로만 쓴다). 풀을 늘리면 어디까지 가는지는 재지 않았다. 그 부하에서 매장 몫이 매장 결제를 지키는지도 재지 않았다([6a](docs/performance/phase6a-channel-isolation.md#한계)).
- 취소의 1분 내 확정 비율은 재지 않았다. 정산은 10만 건까지만 확인했다.
- 프로세스 강제 종료는 자동 테스트가 아니라 측정에서 확인했다.

전체 목록은 [테스트 리포트의 한계](docs/test-report.md#6-검증하지-않은-것과-한계)에 있다.

## 테스트 실행

```bash
./gradlew test
```

JDK 21과 Docker가 필요하다. 세 모듈의 테스트 2,478건을 돌린다. Testcontainers로 MySQL, Mock, 주문 서비스 컨테이너를 띄운다. 캐시가 있는 개발용 노트북에서 약 7~10분 걸렸다. 첫 실행은 이미지와 의존성을 받느라 더 걸린다.

## 문서

| 문서 | 내용 |
|---|---|
| [결정 기록(ADR) 13건](docs/adr/README.md) | 중요한 선택, 검토한 대안, 치른 값 |
| [테스트 리포트](docs/test-report.md) | 불변식·시나리오와 테스트의 대응, 실패에서 고친 것 |
| [운영 안내](docs/operations.md) | 실행, API, 설정, 점검 절차 |
| [명세 기준과 확정 결정](docs/spec/decisions.md) | 시간순 전체 결정 기록 |
| 측정 도구 | [결제 부하·복구](bench/payment/README.md), [정산 배치](bench/settlement/README.md) |

문서에 나오는 "설계 제안서"(명세, PDF)는 이 프로젝트의 기준 문서다. 저장소에는 없으며, 구현에 쓴 값은 [명세 기준과 확정 결정](docs/spec/decisions.md)에 옮겨 적었다.

단계별 설계와 구현 계획은 다음과 같다.

| 단계 | 내용 | 문서 |
|---|---|---|
| 1 | 결제 코어 | [계획](docs/superpowers/plans/2026-12-14-phase1-payment-core.md) |
| 2a | 복구 | [설계](docs/superpowers/specs/2026-12-18-phase2a-recovery-design.md), [계획](docs/superpowers/plans/2026-12-18-phase2a-recovery.md) |
| 2b | 취소 | [설계](docs/superpowers/specs/2026-12-19-phase2b-cancel-design.md), [계획](docs/superpowers/plans/2026-12-19-phase2b-cancel.md) |
| 2c | 라우팅 | [설계](docs/superpowers/specs/2026-12-20-phase2c-routing-design.md), [계획](docs/superpowers/plans/2026-12-20-phase2c-routing.md) |
| 3 | 포인트 | [설계](docs/superpowers/specs/2026-12-22-phase3-point-design.md), [계획](docs/superpowers/plans/2026-12-23-phase3-point.md) |
| 4a | 매입 대사 | [설계](docs/superpowers/specs/2026-12-23-phase4a-reconciliation-design.md), [계획](docs/superpowers/plans/2026-12-24-phase4a-reconciliation.md) |
| 4b | 지급·입금 대사 | [설계](docs/superpowers/specs/2026-12-25-phase4b-payout-deposit-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4b-payout-deposit.md) |
| 4c | 영업일 마감 | [설계](docs/superpowers/specs/2026-12-25-phase4c-settlement-close-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4c-settlement-close.md) |
| 4d | 스케줄·비동기 실행 | [설계](docs/superpowers/specs/2026-12-25-phase4d-schedule-async-design.md), [계획](docs/superpowers/plans/2026-12-25-phase4d-schedule-async.md) |
| 5a | 소유권 | [설계](docs/superpowers/specs/2026-12-26-phase5a-ownership-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5a-ownership.md) |
| 5b | 지표와 알림 | [설계](docs/superpowers/specs/2026-12-26-phase5b-metrics-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5b-metrics.md) |
| 5c | 정산 10만 건 | [설계](docs/superpowers/specs/2026-12-26-phase5c-batch-100k-design.md), [계획](docs/superpowers/plans/2026-12-26-phase5c-batch-100k.md), [측정](docs/performance/phase5c-settlement-batch.md) |
| 5d | 부하와 복구 시간 | [설계](docs/superpowers/specs/2026-12-27-phase5d-load-recovery-design.md), [계획](docs/superpowers/plans/2026-12-27-phase5d-load-recovery.md), [측정](docs/performance/phase5d-payment-load-recovery.md) |
| 5e | 리포트, ADR, 시연 | [설계](docs/superpowers/specs/2026-12-28-phase5e-report-adr-demo-design.md), [계획](docs/superpowers/plans/2026-12-28-phase5e-report-adr-demo.md) |
| 6a | 매장 결제 격리 | [설계](docs/superpowers/specs/2026-12-30-phase6a-channel-isolation-design.md), [계획](docs/superpowers/plans/2026-12-30-phase6a-channel-isolation.md), [측정](docs/performance/phase6a-channel-isolation.md) |
| 6b | 금액 확정본과 부분 취소 | [설계](docs/superpowers/specs/2027-01-01-phase6b-partial-cancel-design.md), [계획](docs/superpowers/plans/2027-01-01-phase6b-partial-cancel.md), [측정](docs/performance/phase6b-partial-cancel.md) |
| 6c | 주문 서비스 분리와 Outbox | [설계](docs/superpowers/specs/2027-01-01-phase6c-order-outbox-design.md), [계획](docs/superpowers/plans/2027-01-01-phase6c-order-outbox.md), [측정](docs/performance/phase6c-order-outbox.md) |
