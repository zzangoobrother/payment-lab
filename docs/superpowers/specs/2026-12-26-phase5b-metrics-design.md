# Phase 5b 설계 — 지표, 로컬 대시보드, 알림 규칙

2026-12-26 작성 · 기준 문서: `~/Downloads/올리브영_통합결제플랫폼_아키텍처_제안서.pdf` p.9(RECOVERY), p.16(ADR), p.17(QUALITY & OBSERVABILITY) · 앞 결정: `docs/spec/decisions.md`에서 "Phase 5"로 이월한 지표·알림 항목

## 1. 목적과 위치

지금 운영 상태는 로그, 운영 API, 직접 치는 SQL로만 안다. 승인율이 떨어졌는지, 복구가 밀리는지, 정산 스케줄이 막혔는지를 사람이 찾아봐야 한다. 30분 초과 알림도 커밋 직후 WARN 로그 한 줄이라, 그 사이에 프로세스가 죽으면 남지 않는다(Phase 2a의 알려진 한계).

PDF p.17은 다음을 모니터링 항목으로 정한다.

- 승인 성공/거절/미확정 비율을 결제사·채널·단계로 분리. 정상 거절을 시스템 장애로 집계하지 않는다.
- p50/p95/p99 응답시간, 회로 상태, 외부 API 타임아웃, DB 풀/락 대기, 복구 backlog/age.
- 매입 지연 건수, 지급 예정일 경과 미입금, 차이 금액, 불일치 이슈의 평균 처리시간.

5b는 이것을 지표로 내고, 로컬 대시보드로 보고, 규칙으로 알린다. 5c(배치 측정)와 5d(부하·복구 측정)가 이 지표를 읽고, 5e가 시연에 쓴다.

## 2. 목표 · 비목표 · 반목표

**목표**
- PDF p.17의 모니터링 항목과 앞 단계가 Phase 5로 미룬 지표가 모두 하나 이상의 지표에 대응한다(5.9의 표).
- `docker compose`로 Prometheus와 Grafana를 띄우면 저장소에 든 대시보드와 규칙이 손대지 않고 바로 보인다.
- 알림 규칙은 자동 테스트로 검증한다.

**비목표**
- 외부 발송(Slack, 메일)과 Alertmanager. 알림은 Prometheus와 Grafana 화면에서 본다.
- 분산 추적, 로그 수집, Mock Gateway의 지표, 지표의 장기 보관.
- 부하 스크립트와 실측(5d), 배치 측정(5c). 배치 실행 시간은 `settlement_job_run`에 이미 있다.
- 결제 한 건 단위의 전환율. 결제 시도(Attempt) 단위로 센다. 결제사를 부르지 않는 포인트 단독 결제는 시도 지표에 없고 HTTP 지표에만 있다.
- 지표로 정확한 건수를 맞추는 것. 건수의 기준은 DB 원장이다.

**반목표 (기능이 동작해도 이것이 생기면 실패다)**
- 지표 기록의 실패가 결제·취소·복구·정산의 결과나 응답을 바꾼다.
- 상태 집계가 복구 작업자나 라우팅 정책 갱신을 늦춘다.
- 결제 ID, 주문 참조, 회원·단말·운영자 ID, 외부 거래 ID, 토큰, 예외 메시지가 태그로 나간다.
- 지표 경로가 결제 API와 같은 포트로 인증 없이 열린다.
- 롤백된 결과가 집계된다.
- 정상 거절이 장애 비율이나 알림에 들어간다.

## 3. 제약

- Spring Boot 4.2.0, Java 21, MySQL 9.7. 새 실행 의존성은 `micrometer-registry-prometheus` 하나다(버전은 Boot BOM). 지금 Gradle 캐시에 없어 첫 빌드는 온라인이어야 한다.
- 잠금 순서와 트랜잭션 경계를 바꾸지 않는다. 결제사 호출은 계속 트랜잭션 밖이다.
- 결제사는 `PaymentAttempt`에, 채널은 `Payment`에 이미 있다. 결제사 포트(`AuthorizationRequest` 등)에는 채널이 없고, 넣지 않는다.
- 공용 스케줄 스레드는 2개이고 라우팅 정책 갱신과 복구 작업자가 쓴다(`application.yml`).
- 로컬에서 앱은 호스트에서 `bootRun`으로 돌고 나머지는 compose에 있다.

## 4. 접근 방법

### 4.1 범위 (사용자 결정)

| 안 | 장단점 | 결과 |
|---|---|---|
| 지표만 | 가장 작다. 추이를 볼 화면이 없다 | 배제 |
| 지표 + 로컬 대시보드 | 5d·5e에서 바로 쓴다. 미뤄 둔 "알림"은 남는다 | 배제 |
| 지표 + 대시보드 + 알림 규칙(외부 발송 제외) | 이월한 "지표·알림"을 모두 채운다. 규칙과 그 테스트가 는다 | **선택** |

### 4.2 값을 얻는 곳 (사용자 결정)

| 안 | 장단점 | 결과 |
|---|---|---|
| A. 전부 주기적 SQL | 재시작해도 값이 맞고 결제 코드를 건드리지 않는다. 응답시간 분포를 구할 수 없고 거래가 쌓일수록 무거워진다 | 배제 |
| B. 사건은 코드, 상태는 앱의 주기적 SQL | 비율·지연·적체를 모두 구하고 Java 테스트로 검증한다. 커밋 직후 죽으면 그 건은 카운터에서 빠진다 | **선택** |
| C. B와 같되 상태 SQL은 외부 exporter | 인스턴스가 여럿이어도 값이 한 번만 나온다. 테이블·상태 이름이 앱 밖에 복제되고 컨테이너와 DB 계정이 는다 | 배제 |

비율과 지연은 사건이 난 순간에만, 적체는 DB에서만 정확히 알 수 있다. 앱이 메모리에서 적체를 더하고 빼는 방식은 재시작과 여러 인스턴스에서 틀리므로 후보에 넣지 않았다.

## 5. 설계

지표 이름은 Micrometer 표기다. Prometheus에서는 `.`이 `_`로 바뀌고 카운터에 `_total`, 타이머에 `_seconds`가 붙는다.

### 5.1 노출

- `management.server.port`를 8081, `management.server.address`를 `127.0.0.1`로 두고 `health,info,prometheus`를 연다. 결제 API 포트(8080)에서는 `/actuator/**`가 더 이상 열리지 않는다.
- 두 값은 환경 변수(`MANAGEMENT_SERVER_PORT`, `MANAGEMENT_SERVER_ADDRESS`)로 바꿀 수 있다. Spring Boot의 기본 바인딩이라 코드가 필요 없다.
- 지표 경로에 인증은 두지 않는다. 같은 호스트에서만 닿는 것이 경계다. 다른 호스트에 열려면 네트워크에서 막아야 한다고 README에 적는다.
- Docker Desktop의 컨테이너는 `host.docker.internal`로 호스트의 `127.0.0.1` 포트에 닿는다(2026-12-26 이 맥에서 확인). 리눅스의 Docker Engine에서는 닿지 않으므로 주소를 바꿔야 한다. README에 적는다.
- 테스트는 컨텍스트를 여러 개 캐시하므로 관리 포트를 고정하면 충돌할 수 있다. 테스트에서는 고정 포트를 쓰지 않는다.

### 5.2 결제 시도의 결과

카운터 `payment.attempt.results`

| 태그 | 값 |
|---|---|
| `provider` | 결제사 이름 |
| `channel` | `ONLINE`, `POS` |
| `operation` | `AUTHORIZE`, `CANCEL`, `COMPENSATION_CANCEL` |
| `phase` | `INITIAL`(결제사의 첫 응답을 반영), `RECOVERY`(복구 조회로 확정) |
| `result` | `APPROVED`, `DECLINED`, `UNKNOWN`, `NOT_SENT` (취소에서 `APPROVED`는 취소 확정, `DECLINED`는 취소 거절) |
| `reason` | `NOT_SENT`일 때만 `CONNECT_FAILED`, `CIRCUIT_OPEN`, `BULKHEAD_FULL`, `CONFIRMED_NOT_PROCESSED`. 나머지는 `NONE` |

PDF의 "단계"는 `operation`과 `phase` 둘로 나눠 해석했다.

**세는 규칙**
- 시도 하나는 `INITIAL`을 최대 한 번, `RECOVERY`를 최대 한 번 센다.
- `INITIAL`은 첫 응답이 실제로 반영됐을 때 센다. 이미 다른 경로가 처리해 버려진 응답은 세지 않는다. 우회로 닫힌 시도는 `INITIAL`·`NOT_SENT`다. 보상 취소의 전송 결과도 `INITIAL`이다.
- `RECOVERY`는 조회로 **확정됐을 때만** 센다(`UNKNOWN` 없음). 재예약은 세지 않는다. 첫 응답을 반영하지 못하고 죽은 시도는 `INITIAL` 없이 `RECOVERY`만 있다.
- 금액이 달라 미확정으로 둔 응답은 `UNKNOWN`이다.
- 카드가 승인됐지만 포인트를 확정하지 못해 보상으로 넘어간 시도도 `AUTHORIZE`·`APPROVED`다. 카드 승인은 실제로 났기 때문이다. 보상은 `COMPENSATION_CANCEL`로 따로 보인다.

- 나올 수 있는 태그 조합은 기동할 때 0으로 만들어 둔다(설정된 결제사 × 채널 × 아래 조합). 그러지 않으면 처음 생긴 장애가 한 수집 간격에 몰렸을 때 `increase`가 그 증가를 보지 못해 비율 알림이 놓친다.

| `operation` | `INITIAL` | `RECOVERY` |
|---|---|---|
| `AUTHORIZE` | `APPROVED`, `DECLINED`, `UNKNOWN`, `NOT_SENT`(`CONNECT_FAILED`·`CIRCUIT_OPEN`·`BULKHEAD_FULL`) | `APPROVED`, `DECLINED`, `NOT_SENT`(`CONFIRMED_NOT_PROCESSED`) |
| `CANCEL`, `COMPENSATION_CANCEL` | `APPROVED`, `DECLINED`, `UNKNOWN` | `APPROVED`, `DECLINED`, `NOT_SENT`(`CONFIRMED_NOT_PROCESSED`) |

**이 규칙으로 구하는 비율** (`AUTHORIZE` 기준)

| 비율 | 식 |
|---|---|
| 최초 승인율·거절율·미확정율 | `INITIAL`의 각 결과 ÷ `INITIAL` 전체 |
| 최종 승인율 | `APPROVED`(두 phase) ÷ `UNKNOWN`을 뺀 전체(두 phase) |
| 장애 비율 | `INITIAL`의 (`UNKNOWN` + `NOT_SENT`) ÷ `INITIAL` 전체. **거절은 분자에 없다** |

**기록 위치와 시점**
- 첫 응답과 복구를 구분할 수 있는 곳, 즉 결과를 반영하는 다섯 클래스(`PaymentCompletion`, `CancelCompletion`, `CompensationApplier`, `RecoveryApplier`, `CancellationRecoveryApplier`)에서 기록한다. 이들이 함께 부르는 `AttemptResultApplier`는 어느 단계인지 모른다.
- 트랜잭션의 `afterCommit`에서 센다. 롤백되면 세지 않는다.
- 기록 중의 예외는 기록하는 쪽에서 잡아 로그만 남긴다. `afterCommit`의 예외는 이미 커밋된 뒤에 호출자에게 전파되므로, 잡지 않으면 복구 작업자가 성공한 반영을 `APPLY_ROLLBACK`으로 기록하려 든다.

### 5.3 복구에 걸린 시간

타이머 `payment.recovery.duration` (`provider`, `operation`): `RECOVERY`로 확정된 시도의 생성 시각부터 확정 시각까지. 히스토그램 경계는 10초, 30초, 1분, 5분, 10분, 30분, 1시간이다. 5.2의 `RECOVERY`와 같은 곳에서 함께 기록한다.

PDF p.17의 "Mock 조회가 가능해진 뒤 1분 내 확정 비율"은 기준 시각이 달라 이 타이머로 바로 나오지 않는다. 장애를 푼 시각을 아는 5d의 스크립트가 잰다.

### 5.4 결제사 호출

타이머 `payment.gateway.calls`

| 태그 | 값 |
|---|---|
| `provider` | 결제사 이름 |
| `operation` | `AUTHORIZE`, `INQUIRE_AUTHORIZATION`, `CANCEL`, `INQUIRE_CANCELLATION`, `SUBMIT_ACQUISITION`, `DOWNLOAD_FILE` |
| `outcome` | 포트 결과 타입의 이름(`APPROVED`, `DECLINED`, `NOT_FOUND`, `UNKNOWN`, `FAILED` 등). 예외가 빠져나가면 `EXCEPTION` |
| `reason` | 결과에 사유 코드가 있으면 그 코드(`RESPONSE_TIMEOUT`, `UNEXPECTED_HTTP_STATUS` 등), 없으면 `NONE` |

- **실제로 나간 HTTP 호출만** 잰다. HTTP 어댑터를 감싸는 계측 래퍼를 회로 래퍼 **안쪽**에 둔다. 회로가 열려 부르지 않은 요청이 0ms로 섞이면 지연이 좋아 보이기 때문이다. 시도를 만든 뒤에 막힌 건은 5.2의 `NOT_SENT`로 보인다. 라우터가 처음부터 후보에서 뺀 결제사와 회로가 열려 거부한 취소는 시도 자체가 없어 어느 시도 지표에도 없다. 그것은 회로 상태(5.5)와 HTTP 503(5.6)으로 본다.
- 정산 포트(`SettlementGateway`)도 같은 이름으로 잰다.
- `reason`에는 어댑터가 정한 상수만 넣는다. 결제사가 보낸 `declineCode`, `rejectCode`는 외부 값이라 넣지 않는다.

**타임아웃 구분.** 지금은 응답 타임아웃도 `COMMUNICATION_ERROR`다. 사유 코드 `RESPONSE_TIMEOUT`을 더해, 원인 체인에 연결 타임아웃(`HttpConnectTimeoutException`)이 아닌 `HttpTimeoutException`이 있으면 이 코드를 쓴다. 승인·취소·두 조회와 정산 포트에 모두 적용한다.

- 판정은 바꾸지 않는다. 승인·취소는 계속 `Unknown`, 조회는 `Failed`이고, 회로 집계와 매입 청구의 `noResponse`도 그대로다.
- 응답 헤더를 받은 뒤 본문이 멈춘 경우는 Spring이 스트림을 닫는 방식이라 `HttpTimeoutException`이 나오지 않는다. 이 경우는 `COMMUNICATION_ERROR`로 남긴다(경과 시간으로 추측하지 않는다).
- 연결 실패는 승인에서는 `CONNECT_FAILED`, 나머지에서는 `COMMUNICATION_ERROR` 그대로다.
- 정산 파일 내려받기의 사유는 운영 API 응답과 실행 기록의 실패 상세에 나갈 수 있다. 값이 하나 느는 것이고 형식은 같다.

**채널별 지연.** 결제사 포트는 채널을 모르므로, 채널을 아는 `PaymentService`와 `CancelService`가 포트 호출을 감싸 타이머 `payment.attempt.call`(`provider`, `channel`, `operation`은 `AUTHORIZE`·`CANCEL`)을 따로 잰다. 회로·Bulkhead가 막아 부르지 않은 건(`CIRCUIT_OPEN`, `BULKHEAD_FULL`)은 재지 않는다. 복구 작업자의 호출에는 채널별 지연이 의미가 없어 `payment.gateway.calls`에만 있다.

### 5.5 회로와 Bulkhead

| 지표 | 종류 | 태그 | 뜻 |
|---|---|---|---|
| `payment.gateway.circuit.state` | 게이지 | `provider`, `state` | 지금 상태인 것만 1, 나머지는 0 |
| `payment.gateway.circuit.transitions` | 카운터 | `provider`, `to` | 상태 전이 횟수. 기동할 때 0으로 만들어 둔다(첫 전이를 `increase`가 놓치지 않게) |
| `payment.gateway.bulkhead.available` | 게이지 | `provider` | 남은 동시 호출 자리 |

회로는 30초 뒤 스스로 HALF_OPEN이 되므로 게이지만으로는 짧은 열림을 놓칠 수 있어 전이 횟수를 함께 둔다. `ProviderCircuits`가 회로를 레지스트리 없이 직접 만들고 필요한 값이 셋뿐이라 `resilience4j-micrometer`는 더하지 않는다.

### 5.6 HTTP, DB 풀, 락

- HTTP: Spring Boot의 `http.server.requests`를 그대로 쓴다. 히스토그램을 켜고 500ms 경계를 넣는다(PDF p.17의 1차 목표). p50/p95/p99는 Prometheus가 히스토그램에서 계산한다. 앱이 계산한 백분위는 인스턴스끼리 합칠 수 없어 쓰지 않는다.
- `payment.gateway.calls`, `payment.attempt.call`, `hikaricp.connections.acquire`(커넥션을 얻기까지 기다린 시간)도 히스토그램을 켠다.
- 히스토그램의 기대 범위를 10ms~10초로 두어 버킷 수를 줄인다. `payment.recovery.duration`은 5.3의 경계만 쓴다.
- DB 풀: Spring Boot가 내는 `hikaricp.connections.*`를 쓴다.
- 락 대기: `SHOW GLOBAL STATUS`의 `Innodb_row_lock_waits`(누적 횟수), `Innodb_row_lock_time`(누적 ms), `Innodb_row_lock_current_waits`(지금 기다리는 수)를 `mysql.row.lock.waits`, `mysql.row.lock.time`, `mysql.row.lock.current.waits`로 낸다. 앞의 둘은 카운터다.
  - **서버 전체의 값이다.** 로컬에서는 Mock도 같은 MySQL을 쓰므로 Mock의 대기가 섞인다. 대시보드 패널 설명과 문서에 적는다.

### 5.7 주기적 상태 집계

앱이 주기적으로 SQL을 돌려 게이지를 갱신한다. 위치는 `ops` 패키지다("운영 API, 모니터링, 감사" 영역).

**복구** (15초마다)

| 지표 | 태그 | 뜻 |
|---|---|---|
| `payment.recovery.tasks` | `task_type`, `state`(`PENDING`, `PARKED`) | 작업 수. `PENDING`에는 진행 중인 결제의 예약도 들어 있어 이 값만으로 적체를 판단하지 않는다 |
| `payment.recovery.overdue` | `task_type` | 실행 시각이 지났고 선점되지 않은 `PENDING` 수 |
| `payment.recovery.overdue.age.max` | `task_type` | 그중 가장 오래 밀린 시간(초). 없으면 0 |
| `payment.recovery.unresolved.age.max` | `task_type` | 작업이 `PENDING`·`PARKED`이고 시도가 `SENDING`·`UNKNOWN`인 것 가운데 가장 오래된 시도의 나이(초). 없으면 0 |
| `payment.recovery.unresolved.long` | `task_type` | 그중 나이가 `payment.recovery.alert-after`(30분) 이상인 수 |

작업 유형과 상태의 조합은 행이 없어도 0으로 낸다.

선점 실패는 DB에 남지 않으므로(선점 트랜잭션이 롤백된다) `RecoveryWorker`가 선점 예외를 잡는 곳에서 직접 기록한다. 적체만 보면 선점이 막힌 것과 처리량이 모자란 것을 구분할 수 없다.

| 지표 | 종류 | 뜻 |
|---|---|---|
| `payment.recovery.claim.failures` | 카운터 | 선점 실패 누계. 기동할 때 0으로 만들어 둔다 |
| `payment.recovery.claim.consecutive.failures` | 게이지 | 연속 실패 수. 선점이 예외 없이 끝나면 0으로 되돌린다. 가져올 작업이 없었던 것도 예외 없이 끝난 것이다 |

알림은 연속 실패로만 한다. 누계로 알리면 정상 처리 사이에 드문드문 난 실패와 첫 행에 막힌 것을 구분하지 못한다.

**DB 락** (15초마다): 5.6의 세 값.

**정산** (1분마다)

| 지표 | 태그 | 뜻 |
|---|---|---|
| `settlement.issues` | `issue_type`, `handling`, `provider`, `status`(`WAITING`, `OPEN`) | 미해소 이슈 수. 결제사가 없으면 `NONE` |
| `settlement.issue.difference` | `issue_type`, `provider` | `OPEN` 이슈의 차이 금액 절댓값의 합(원). 차이가 비어 있는 이슈는 빠진다 |
| `settlement.issue.resolution.avg` | `issue_type`, `status`(`RESOLVED`, `CLOSED`) | 최근 30일에 끝난 이슈의 평균 처리시간(초). 5.8 |
| `settlement.issue.resolution.count` | 위와 같음 | 그 평균의 건수 |
| `settlement.schedule.days` | `status`(`OPEN`, `EXPIRED`) | 영업일 수 |
| `settlement.schedule.expired.recent` | 없음 | 최근 3일 안에 `EXPIRED`가 된 영업일 수 |
| `settlement.schedule.open.age.max` | 없음 | 가장 오래된 `OPEN` 영업일이 끝난 뒤 지난 시간(초). 없으면 0 |
| `settlement.schedule.missing.days` | 없음 | 스케줄이 켜져 있을 때, 지금쯤 행이 열렸어야 하는데 없는 영업일 수. 꺼져 있으면 0 |
| `settlement.close.prepared.age` | 없음 | `PREPARED`로 남은 회차가 준비된 뒤 지난 시간(초). 없으면 0 |
| `settlement.reconcile.latest` | `status`(`RUNNING`, `SUCCEEDED`, `FAILED`, `ABANDONED`) | 실행 ID가 가장 큰 대사의 상태인 것만 1, 나머지는 0. 대사가 없으면 모두 0 |
| `settlement.reconcile.last.success` | 없음 | 마지막으로 성공한 대사가 시작한 시각(epoch 초). 없으면 지표도 없다 |

- 매입 지연은 기준이 다른 둘을 따로 보인다. `NOT_ACQUIRED`의 `OPEN`은 원장 영업일 + `acquisition-due-days`가 지나도 매입되지 않은 것이고, `ACQUISITION_LATE`는 원장 영업일보다 뒤의 영업일에 매입된 것이다. 기본 설정에서 다음 날 매입된 건은, 종류와 원승인이 청구와 맞아 비교 대상이 되면 뒤의 것에만 든다. 둘을 더하지 않는다. 지급 예정일이 지난 미입금은 `NOT_DEPOSITED`와 `DEPOSIT_SHORT`의 `OPEN`이고 금액은 `settlement.issue.difference`다.
- 이슈 지표는 **지금 DB에 커밋된 이슈 행의 집계**다. 대사를 돌리지 않으면 기한이 지나도 `WAITING`에 머물고, 대사가 도중에 실패하면 그때까지 커밋한 판정과 앞선 대사의 판정이 섞인다. 지표가 원천 테이블로 따로 판정하면 운영 API와 답이 달라지므로 그대로 쓴다. 대신 `settlement.reconcile.latest`로 가장 최근 대사의 상태를 보인다. `SUCCEEDED`가 아니면 이슈 값이 일부만 갱신됐을 수 있다. 프로세스가 죽은 대사는 다음 작업이 시작될 때까지 `RUNNING`으로 남으므로 이 상태도 낸다. 선후는 시작 시각이 아니라 실행 ID로 정한다(시각은 같을 수 있다).
- 영업일 행만 보면 스케줄이 막힌 것을 놓친다. 주기는 `PREPARED` 회차를 이어 가지 못하면 영업일 행을 열기 전에 끝나므로, 행이 없어 `OPEN`도 `EXPIRED`도 생기지 않는다. 그래서 있어야 할 행이 없는 것(`missing.days`)과 남은 회차(`prepared.age`)를 따로 본다. `missing.days`의 날짜 범위는 `DailyChainWorker`가 행을 여는 범위와 같은 계산을 쓴다.
- `EXPIRED`는 되돌리는 명령이 없어 총수로 알리면 알림이 영원히 켜져 있다. 그래서 최근 것만 따로 센다.
- 차이 금액의 절댓값은 `DECIMAL`로 바꾼 뒤 구한다. `BIGINT` 최솟값의 `ABS`는 오류다.

**포인트** (1분마다)

| 지표 | 뜻 |
|---|---|
| `point.balance`, `point.reserved` | 전체 계정의 잔액 합, 예약 합 |
| `point.reservations.held` | `HELD` 예약 수 |
| `point.reservations.held.age.max` | 가장 오래된 `HELD` 예약의 나이(초). 없으면 0 |

**실행 방식**
- 전용 데몬 스레드 하나에서 돈다. 공용 스케줄 스레드를 쓰지 않는다(`SettlementScheduler`와 같은 방식).
- 묶음(복구, DB 락, 정산, 포인트)마다 따로 실행하고 실패를 따로 잡는다. 한 묶음의 실패가 다른 묶음을 막지 않는다. 쿼리 제한 시간은 5초다.
- 실패하면 마지막 값을 그대로 둔다. 값을 지우면 켜져 있어야 할 알림이 꺼진다. 대신 `payment.metrics.snapshot.last.success`(`group`, epoch 초, 처음에는 0)로 값이 멈춘 것을 알린다.
- 갱신에서 사라진 조합(예: 모두 해소된 이슈 유형)은 지표에서도 사라진다.
- 읽기만 하고 잠그지 않는다. 시각은 앱의 `Clock`을 쓴다.
- 설정: `payment.metrics.snapshot.enabled`(기본 true), `interval`(15s), `settlement-interval`(1m, 정산과 포인트). 통합 테스트는 끄고 직접 부른다(복구 작업자와 같은 방식).
- 인스턴스가 여럿일 때 규칙과 대시보드가 값을 합치는 방법은 값의 성격으로 정한다.

| 성격 | 지표 | 합치는 방법 |
|---|---|---|
| 각자 센 사건 | 시도 결과, 호출 타이머, HTTP, 회로 전이, 선점 실패 누계 | `sum` |
| 같은 DB나 서버를 본 값 | 5.7의 SQL 집계, `mysql.row.lock.*`(카운터여도) | `max`. `missing.days`는 스케줄을 켠 인스턴스만 값을 내므로 `max`로 맞는다 |
| 인스턴스마다 다른 상태 | 연속 선점 실패, 회로 상태, Bulkhead, 커넥션 풀, 집계의 마지막 성공 시각 | 합치지 않고 `instance`별로 본다. 합치면 A와 B가 번갈아 잠깐씩 실패한 것이 한 곳의 1분 지속으로 보인다 |
| 하나만 1인 상태 | `settlement.reconcile.latest` | 합치지 않고 `instance`별로 본다. 집계 시각이 달라 `max`면 두 상태가 함께 1이 된다 |

### 5.8 V14: 이슈가 `OPEN`이 된 시각

`first_seen_at`은 기한 전 대기(`WAITING`)로 처음 본 시각일 수 있고, `WAITING`에서 바로 해소된 이슈는 불일치인 적이 없다. 둘을 가르려면 `OPEN`이 된 시각이 필요하다. `reconciliation_issue`에 `opened_at DATETIME(6) NULL`을 더한다.

| 전이 | `opened_at` |
|---|---|
| 새 이슈가 `OPEN` | 지금 |
| 새 이슈가 `WAITING` | 비움 |
| `WAITING`·`RESOLVED`·`CLOSED` → `OPEN` | 지금 |
| `OPEN` → `OPEN` | 그대로(비어 있으면 비운 채로) |
| 어느 상태에서든 → `WAITING` | 비움 |
| `RESOLVED`·`CLOSED`로 끝남 | 그대로 |
| 수동 종결한 이슈를 같은 금액으로 다시 봄 | 그대로 |

- 처리시간은 `resolved_at − opened_at`이다. 다시 열린 이슈는 마지막으로 열린 때부터 잰다.
- **기존 행은 비워 둔다.** V14 전에 `OPEN`이던 이슈의 시각은 알 수 없고, 다음 대사에서 지금 시각을 넣으면 처리시간이 실제보다 짧아진다. 비어 있는 이슈는 평균에서 뺀다.
- 인덱스 둘을 더한다. `reconciliation_issue (opened_at, resolved_at)`은 불일치인 적 없는 대량의 `RESOLVED` 행을 건너뛰기 위해서고, `point_reservation (status, created_at)`은 상태 인덱스가 없어 `HELD`를 셀 때마다 전체를 읽는 것을 막기 위해서다.
- **V14를 적용하기 전에 옛 버전 앱을 모두 내린다**(V13과 같은 규칙). 옛 앱은 이 컬럼을 몰라, 새 앱이 끝낸 이슈를 다시 열 때 앞선 `opened_at`을 남긴다. 그러면 끝나 있던 기간까지 처리시간에 들어간다.

### 5.9 PDF·이월 항목과의 대응

| 항목 | 지표 |
|---|---|
| 승인/거절/미확정 비율(결제사·채널·단계) | `payment.attempt.results` |
| p50/p95/p99 응답시간 | `http.server.requests`, `payment.gateway.calls` |
| 결제사·채널별 지연(2c 이월) | `payment.attempt.call` |
| 회로 상태 | `payment.gateway.circuit.*` |
| 외부 API 타임아웃 | `payment.gateway.calls{reason=RESPONSE_TIMEOUT}` |
| DB 풀/락 대기 | `hikaricp.connections.*`, `mysql.row.lock.*` |
| 복구 backlog/age, 30분 초과, 연속 선점 실패(2a·2b 이월) | `payment.recovery.*` |
| 매입 지연, 미입금, 차이 금액 | `settlement.issues`, `settlement.issue.difference` |
| 이슈 평균 처리시간 | `settlement.issue.resolution.*` |
| 스케줄 막힘·`EXPIRED`(4d 이월) | `settlement.schedule.*`, `settlement.close.prepared.age` |
| 포인트 잔액·예약 적체(3 이월) | `point.*` |

### 5.10 알림 규칙

수치는 실측 전의 가정이다. 5d에서 실측한 뒤 고친다.

| 이름 | 조건 | 등급 |
|---|---|---|
| `UnresolvedOver30Minutes` | `payment.recovery.unresolved.long` > 0 | critical |
| `RecoveryStuck` | `payment.recovery.overdue.age.max` > 60초가 2분 지속 | critical |
| `RecoveryClaimFailing` | `payment.recovery.claim.consecutive.failures` ≥ 3이 1분 지속 | critical |
| `RecoveryTaskParked` | `PARKED` 작업 > 0 | warning |
| `CircuitOpened` | 최근 5분에 `OPEN` 전이가 있거나 지금 `OPEN`·`FORCED_OPEN` | warning |
| `AuthorizationFailureRatioHigh` | 결제사별 장애 비율(5.2) > 20%, 5분 동안 20건 이상일 때만 | warning |
| `PaymentApiSlow` | `POST /v1/payments`의 p95 > 500ms가 5분 지속 | warning |
| `ConnectionPoolExhausted` | `hikaricp.connections.pending` > 0이 1분 지속 | warning |
| `ScheduleDayExpired` | `settlement.schedule.expired.recent` > 0 | critical |
| `ScheduleDayStuck` | `settlement.schedule.open.age.max` > 48시간 | warning |
| `ScheduleDayMissing` | `settlement.schedule.missing.days` > 0이 30분 지속 | critical |
| `SettlementCloseStuck` | `settlement.close.prepared.age` > 1시간 | critical |
| `DepositOverdue` | `NOT_DEPOSITED`·`DEPOSIT_SHORT`의 `OPEN` > 0 | warning |
| `MetricsSnapshotStale` | 묶음의 마지막 성공이 5분보다 오래됨 | warning |
| `AppDown` | `up == 0`이 1분 지속 | critical |

- `ScheduleDayStuck`의 48시간은 기본 `submit-wait`(24시간)에 하루를 더한 값이다.
- 알림마다 무엇을 볼지 README의 해당 절을 가리키는 설명을 붙인다.
- Phase 2a의 30분 초과 WARN 로그는 그대로 둔다. 로그는 어느 결제인지, 지표는 지금 남아 있는지를 알려 준다.

### 5.11 compose와 대시보드

- compose에 Prometheus와 Grafana를 `monitoring` 프로파일로 더한다. 지금의 `docker compose up -d --build`는 그대로 MySQL과 Mock만 띄운다. `docker compose --profile monitoring up -d`로 함께 띄운다.
- 이미지는 고정한다: `prom/prometheus:v3.13.1`, `grafana/grafana:13.1.1`. 포트는 `127.0.0.1:9090`, `127.0.0.1:3000`에만 연다.
- 수집 간격은 15초, 대상은 `host.docker.internal:8081`이다.
- 설정, 규칙, 데이터 소스, 대시보드 JSON은 저장소의 `monitoring/` 아래에 두고 읽기 전용으로 마운트한다. Grafana는 로컬 전용이라 로그인 없이 보기 권한으로 연다.
- 대시보드는 하나다. 위에서부터 급한 순서다.

```
[켜진 알림 수] [30분 초과 미확정] [격리된 작업] [열린 회로] [앱 상태]
── 결제 ─────────────────────────────────────────────────────
 최초 결과 비율(승인/거절/미확정/미전송)   최종 승인율(결제사·채널)
 결제 API p50/p95/p99 (500ms 기준선)       장애 비율(결제사별)
── 결제사 ───────────────────────────────────────────────────
 호출 지연 p95(결제사·작업)  채널별 지연 p95  타임아웃·실패 사유
 회로 상태  Bulkhead
── 복구 ─────────────────────────────────────────────────────
 밀린 작업 수와 지연   가장 오래된 미확정   복구 소요 p50/p95
── 정산·포인트 ──────────────────────────────────────────────
 기한 초과 미매입  늦은 매입  미입금 건수·금액  유형별 이슈·차이 금액  평균 처리시간
 영업일 OPEN/EXPIRED/누락  최근 대사 상태·마지막 성공  포인트 잔액·예약
── DB ───────────────────────────────────────────────────────
 커넥션 사용·대기   커넥션 획득 p95   행 잠금 대기(서버 전체)
```

채널과 결제사는 대시보드 위쪽의 선택 값으로 거른다. 채널이 없는 지표에는 적용하지 않는다.

## 6. 완료 조건

| ID | 상황 | 기대 |
|---|---|---|
| M-1 | 승인, 거절, 응답 유실, 연결 실패 후 우회를 각각 한 건 | `payment.attempt.results`가 5.2의 태그로 각각 1 증가. 우회는 결제사 A의 `NOT_SENT`와 B의 `APPROVED`로 두 건 |
| M-2 | 응답이 유실된 승인을 복구가 조회로 승인 확정 | `INITIAL`·`UNKNOWN` 1, `RECOVERY`·`APPROVED` 1, `payment.recovery.duration` 1건. 확정 전의 재예약은 세지 않는다 |
| M-3 | 취소와 보상 취소의 확정·거절·미확정 | `CANCEL`과 `COMPENSATION_CANCEL`로 나뉘어 M-1, M-2와 같은 규칙 |
| M-4 | 결과 반영 트랜잭션이 롤백됨 | 세지 않는다 |
| M-5 | 같은 결과가 이미 반영돼 버려진 응답, 멱등 재생 | 세지 않는다 |
| M-6 | 지표 기록이 예외를 던짐 | 결제·취소·복구의 응답과 DB 상태가 정상일 때와 같다. 복구 작업에 실패가 기록되지 않는다 |
| M-7 | POS와 ONLINE 결제·취소 | `payment.attempt.results`와 `payment.attempt.call`의 `channel`이 각각 맞다. 회로가 열려 부르지 않은 건은 `payment.attempt.call`에 없다 |
| M-8 | 응답 헤더 타임아웃 / 연결 타임아웃 / 본문 정지 | `RESPONSE_TIMEOUT` / 지금과 같은 사유 / `COMMUNICATION_ERROR`. 판정(`Unknown`, `Failed`, `NotSent`)과 회로 집계는 지금과 같다 |
| M-9 | 실패가 쌓여 회로가 열림 / 시도를 만든 뒤 호출 허가를 못 받음 / 이미 열린 회로에 새 요청이 옴 | 상태 게이지와 전이 카운터가 바뀐다 / `NOT_SENT`·`CIRCUIT_OPEN`이 늘고 `payment.gateway.calls`는 늘지 않는다 / 그 결제사의 시도·호출·전이 지표가 모두 그대로다 |
| M-10 | 복구 작업이 없음 / 기한이 지남 / 선점 중 / 격리 / 30분 경과 | 5.7의 정의대로. 없으면 0 |
| M-11 | 이슈가 `WAITING`에서 바로 해소 / `OPEN`을 거쳐 해소 / 수동 종결 / 다시 열림 | 5.8의 표대로. 앞의 것은 평균에 없다 |
| M-12 | V13까지의 DB에 네 상태의 이슈를 두고 V14 적용 | 기존 행의 `opened_at`은 비어 있고, `OPEN` 행은 대사가 다시 봐도 비어 있다 |
| M-13 | 차이 금액이 `BIGINT` 최솟값인 이슈 | 집계가 실패하지 않는다 |
| M-13a | `PREPARED` 회차의 이어 가기가 계속 실패하고 영업일 행이 하나도 없음 | `settlement.schedule.missing.days`와 `settlement.close.prepared.age`가 0보다 크다. 스케줄이 꺼져 있으면 앞의 것은 0 |
| M-13b | 대사가 성공한 뒤 다음 대사가 일부 이슈를 커밋하고 실패 | 이슈 지표는 커밋된 행과 같고 `settlement.reconcile.latest`는 `FAILED`가 1이다. 시작 시각이 같은 두 실행이면 ID가 큰 쪽이고, 끝나지 않고 남은 실행이면 `RUNNING`이다 |
| M-13c | 복구 작업의 선점이 예외로 실패 | 누계와 연속 실패가 1 증가한다. 다음 선점이 성공하거나 가져올 작업이 없으면 연속 실패만 0이 된다. 작업자의 동작은 지금과 같다 |
| M-14 | 한 묶음의 쿼리가 실패 | 다른 묶음은 갱신된다. 실패한 묶음은 마지막 값을 유지하고 마지막 성공 시각이 멈춘다 |
| M-15 | 결제 포트와 관리 포트에서 `/actuator/prometheus` 요청 | 관리 포트에서만 응답한다 |
| M-16 | 여러 시나리오를 실행한 뒤의 수집 결과 | 결제 ID, 주문 참조, 회원·단말·운영자 ID, 외부 거래 ID, 토큰, `declineCode`가 태그에 없다 |
| M-17 | 규칙 파일 | `promtool check rules`와 규칙마다 켜지는 경우·켜지지 않는 경우를 담은 `promtool test rules`가 통과. 거절만 많을 때 `AuthorizationFailureRatioHigh`가 켜지지 않고, 0이던 `UNKNOWN`이 한 수집 간격에 몰려 생기면 켜진다. 성공 사이에 흩어진 선점 실패나, 두 인스턴스가 40초씩 번갈아 실패한 것으로는 `RecoveryClaimFailing`이 켜지지 않는다 |
| M-18 | 규칙과 대시보드가 쓰는 지표 이름 | Prometheus가 스스로 만드는 것(`up`, `ALERTS`)을 뺀 나머지가 앱의 실제 수집 결과에 모두 있다(이름이 바뀌었는데 화면만 조용히 비는 것을 막는다). `up`과 `ALERTS`는 M-19에서 확인한다 |
| M-19 | 빈 볼륨에서 compose와 앱을 띄우고 결제 몇 건을 보냄 | Prometheus의 대상이 `UP`이고, 앱을 내리면 `AppDown`이 켜지고, 대시보드의 결제·결제사 패널에 값이 있다. 실제로 띄워 확인하고 화면을 남긴다 |
| M-20 | T01~T11과 기존 테스트 전부 | 통과 |

M-20에서 응답 타임아웃을 `COMMUNICATION_ERROR`로 기대하던 테스트는 `RESPONSE_TIMEOUT`으로 바꾼다(5.4가 정한 변경). 그 밖에 기대값을 바꿔야 하는 테스트가 있으면 이유와 함께 `decisions.md`에 적는다.

## 7. 빌더에게 맡기는 것

- 클래스와 메서드 이름, 계측 래퍼와 기록기의 모양, `afterCommit` 등록을 어디에 묶을지.
- `payment`·`recovery`·`gateway`가 Micrometer를 직접 쓸지, 얇은 기록기를 둘지. 도메인 패키지는 Micrometer를 import하지 않는다.
- 상태 집계의 SQL 모양과 게이지 등록 방법(`MultiGauge` 등). 사라진 조합이 지표에서도 사라지면 된다.
- 테스트에서 관리 포트를 다루는 방법, `promtool`을 부르는 방법(Testcontainers로 같은 Prometheus 이미지를 쓰는 것이 자연스럽다).
- 대시보드 패널의 크기와 색.

## 8. 문서

- `decisions.md`: "Phase 5b 지표 결정" 절(4장의 선택과 이유, 세는 규칙, V14, 알림 수치가 가정이라는 것, 한계). 사유 표에 `RESPONSE_TIMEOUT`을 더하고 `COMMUNICATION_ERROR`의 설명을 고친다. 앞 단계의 "Phase 5로 이월"한 지표 항목에 해소 표시.
- README: 관리 포트, monitoring 프로파일 실행법과 화면 주소, 지표 목록, 알림마다의 대응, 리눅스에서의 주소 설정, V14 적용 전에 옛 앱을 내리는 안내, 5b 소개 한 줄과 설계·계획 링크. "복구 작업 점검" 절의 "지표 감시는 Phase 5 후속 후보다"를 고친다.
- 정확한 건수가 필요할 때 쓰는 SQL을 README에 하나 둔다(시도 상태별 건수). 카운터가 기준이 아님을 보이기 위해서다.

## 9. 이월과 알려진 한계

- 커밋과 `afterCommit` 사이에 프로세스가 죽으면 그 건은 카운터에 없다. 카운터는 재시작하면 0부터다(Prometheus의 `rate`·`increase`가 처리한다).
- 앱이 꺼져 있으면 상태 지표도 없다. `AppDown`이 알린다. Prometheus가 꺼져 있으면 아무것도 알리지 않는다.
- 외부로 발송하지 않으므로 화면을 보지 않으면 알 수 없다.
- 락 대기는 MySQL 서버 전체의 값이다. 어느 쿼리나 테이블인지는 알 수 없다.
- 정산 이슈 지표는 대사가 커밋한 판정의 집계다. 대사가 밀리거나 도중에 실패하면 실제보다 늦다.
- 선점을 막는 행의 **식별**(Phase 2b 이월)은 하지 않는다. 지표는 막혔다는 것까지만 알리고, ID는 태그에 넣지 않는다. README의 적체 SQL로 첫 행을 찾는다. `decisions.md`의 이월은 식별만 남긴다.
- 본문 수신 중의 타임아웃은 다른 통신 오류와 구분되지 않는다.
- V14 전에 열린 이슈는 다시 열리기 전까지 평균 처리시간에 들어가지 않는다.
- 지표 경로에 인증이 없다. 로컬 바인딩이 유일한 경계다.
- 미해소 이슈와 포인트 계정의 합계는 행 수에 비례해 읽는다. 10만 건에서의 비용은 5c에서 잰다.
