# payment-lab

Phase 1 결제 코어 학습 프로젝트. 카드 단일 결제의 생성·조회 API를 만들고, 승인/거절/미확정 처리와 멱등 요청·주문 중복 차단을 실제 MySQL 9.7과 별도 프로세스 Mock Gateway로 검증한다.

- 명세·확정 결정: [docs/spec/decisions.md](docs/spec/decisions.md)
- 구현 계획: [docs/superpowers/plans/2026-12-14-phase1-payment-core.md](docs/superpowers/plans/2026-12-14-phase1-payment-core.md)

## 사전 요구사항

- JDK 21 (Gradle toolchain이 요구)
- Docker (테스트의 Testcontainers와 로컬 실행의 MySQL·Mock Gateway)

## 테스트

```bash
./gradlew test
```

Mock Gateway jar를 먼저 만들고 Docker로 MySQL과 Mock Gateway 컨테이너를 띄워 실행한다.

## 로컬 실행

프로젝트 루트에서 순서대로 실행한다.

```bash
# 1. Mock Gateway jar 빌드 (Dockerfile이 build/libs/mock-gateway.jar를 복사한다)
./gradlew :mock-gateway:bootJar

# 2. MySQL(3306)과 Mock Gateway A(8091) 기동
#    MySQL healthcheck(TCP 접속·인증)를 통과한 뒤에만 Mock이 시작된다(depends_on: service_healthy)
docker compose up -d --build

# 3. 앱 기동 (local 프로파일이 MySQL과 Mock Gateway 주소를 설정한다)
./gradlew bootRun --args='--spring.profiles.active=local'
```

Mock Gateway는 승인 기록을 같은 MySQL의 별도 데이터베이스 `mockpg`에 저장한다. Mock이 기동할 때 자신의 Flyway(`mock-gateway`의 마이그레이션)로 `mockpg`와 `mock_authorization` 테이블을 만들므로(`createDatabaseIfNotExist=true`, 빈 볼륨에서도 별도 준비가 필요 없다) Mock을 재시작해도 승인 기록이 남아 조회에 답한다. 앱 데이터베이스(`payment_lab`)와 섞이지 않는다.

결제할 주문은 Phase 1에서 Stub이므로 직접 넣는다.

```bash
docker exec -i payment-lab-mysql mysql -upaymentlab -ppaymentlab payment_lab <<'SQL'
INSERT INTO orders (order_ref, channel, member_id, amount, created_at)
VALUES ('O-1001', 'ONLINE', 1, 80000, NOW(6));
SQL
```

결제 요청 (본문은 엄격 JSON: 중복 키·알 수 없는 enum·소수 금액은 400). `authToken`이 `mock-approve`/`mock-decline`/`mock-delay-<ms>`이면 Mock Gateway가 승인/거절/지연한다.

```bash
curl -i -X POST http://localhost:8080/v1/payments \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: key-0001' \
  -d '{"orderRef":"O-1001","channel":"ONLINE","legs":[{"method":"CARD","amount":80000}],"authToken":"mock-approve"}'
```

응답: 새 결제 최종 201, 비최종 202, 같은 키 재요청 최종 200·비최종 202, 같은 키에 다른 내용 409.

## 복구 설정

앱은 응답이 유실되거나 TX2가 실패한 승인을 `recovery_task`로 추적해 결제사에 조회하고 확정한다. 설정은 `payment.recovery.*`이며 기본값은 다음과 같다.

| 설정 | 기본값 | 의미 |
|---|---|---|
| `enabled` | `true` | 스케줄러 폴링 사용 여부. 통합 테스트는 `false`로 두고 `RecoveryWorker.runOnce`를 직접 호출한다 |
| `poll-interval` | `1s` | 폴링 주기 |
| `max-tasks-per-run` | `10` | 한 번 실행에서 처리할 최대 작업 수 |
| `task-lease` | `30s` | 작업 선점 유효 시간. 결제사별 connect + read timeout 최댓값보다 길어야 하며, 아니면 기동 시 WARN이 남는다 |
| `alert-after` | `30m` | 이 시간이 지나도 미확정이면 운영 로그에 WARN을 한 번 남긴다 |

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

무중단 배포가 필요하다면 먼저 구버전 요청을 처리하는 별도의 LEGACY 계약을 정의해야 한다. `requestedAt`이 없는 요청에 현재 시각을 채워 WINDOWED로 취급하지 않으며, 누락은 계속 400이다.

## 결제사 승인 기록 보존 전제

`WINDOWED` 시도의 확정 미처리 판정(NOT_FOUND_FINAL → FAILED)은 **결제사(Mock) 승인 기록이 끊김 없이 보존된다**는 전제 위에 있다. Mock DB(`mockpg`)가 유실되거나 승인 이전 시점으로 복원되면, 기한이 지난 조회가 실제로 있던 승인을 찾지 못하고 `NOT_PROCESSED`를 **저장**한 뒤 NOT_FOUND_FINAL을 돌려준다. 앱은 이를 FAILED로 확정하고 같은 주문의 재결제를 허용하므로 이중 승인이 될 수 있다. 조회 자체가 판정을 저장하므로 한 번 잘못 저장된 판정은 이후 조회와 승인 요청에도 그대로 쓰인다. 빈 DB 자동 생성(`createDatabaseIfNotExist`, Mock Flyway)은 최초 기동 편의 기능일 뿐 기록 복구를 보장하지 않는다.

Mock DB 유실이나 복원 시점 불일치가 의심되면:

1. 복구 작업자를 멈추고(`payment.recovery.enabled=false`로 재기동) 신규 결제 유입을 차단한다. 작업자가 돌면 조회가 잘못된 `NOT_PROCESSED`를 계속 저장한다.
2. 결제사 측 원장(실제 결제사라면 정산·거래 조회 자료)과 앱의 미확정 건(`payment_attempt.status IN ('SENDING','UNKNOWN')`, `recovery_task.state = 'PENDING'`)을 대조한다. 복원 이후 기간에 FAILED로 확정된 건도 다시 확인한다.
3. 결제사 기록을 바로잡은 뒤 작업자와 결제 유입을 재개한다. 잘못 확정된 건의 정정은 Phase 2b 운영 기능 범위다.

## 복구 작업 점검

선점 실패와 반영 실패는 로그로 구분한다.

- **선점 실패**: `복구 작업 선점 실패, 이번 실행을 마칩니다` (ERROR). 선점 트랜잭션이 롤백돼 lease·`alerted_at`이 기록되지 않고 그 실행이 끝난다. 원인이 특정 행(예: 변환할 수 없는 값)이면 다음 폴링에서도 같은 행에서 실패하므로, 그 뒤의 작업과 30분 알림이 함께 밀린다. DB 전체 장애라면 이전 실행이 끝난 뒤 폴링 간격(fixedDelay, 기본 1초)마다 한 번씩만 다시 시도하며 즉시 반복하지 않는다.
- **반영 실패**: `복구 작업 처리 실패: taskId=..., attemptId=...` (ERROR). 선점은 커밋됐으므로 해당 작업만 lease가 끝난 뒤 다시 시도되고, 같은 실행의 다른 작업은 계속 처리된다.

선점 실패 로그가 연속으로 나오면 기한이 지난 PENDING 작업의 적체를 함께 확인한다.

```sql
SELECT COUNT(*) AS overdue, MIN(next_run_at) AS oldest
FROM recovery_task
WHERE state = 'PENDING' AND next_run_at <= UTC_TIMESTAMP(6);
```

`oldest`가 계속 같고 `overdue`가 늘면 선점이 첫 행에서 막힌 것이다. 문제 행 식별·격리(PARKED 등)는 Phase 2b 운영 기능, 연속 실패와 적체의 지표 감시는 Phase 5 후속 후보다.

## Mock 관리 API 설정

`POST /admin/reset`(승인·미처리 기록 전체 삭제)과 `PUT/DELETE /admin/clock`(시계 조정)은 기본적으로 꺼져 있어 404를 반환한다. 테스트 환경에서만 `MOCKPG_ADMIN_RESET_ENABLED=true`, `MOCKPG_ADMIN_CLOCK_CONTROL_ENABLED=true`로 켠다. docker-compose에서는 켜지 않는다. `GET /admin/stats`는 준비 확인용으로 항상 열려 있다.

종료:

```bash
docker compose down        # 데이터까지 지우려면 -v
```
