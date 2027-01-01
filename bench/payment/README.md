# 결제 부하와 복구 시간 측정 도구

[Phase 5d 설계](../../docs/superpowers/specs/2026-12-27-phase5d-load-recovery-design.md) 6장의 측정을 돌린다. 앱 코드와 Gradle 빌드에는 들어가지 않는다.

## 필요한 것

- Docker(Compose 포함), Python 3(표준 라이브러리만), Java 21(`/usr/libexec/java_home -v 21`로 찾는다)
- **k6를 설치해야 한다**(`brew install k6`). 확인한 버전은 v2.1.0이다. 사용 통계는 보내지 않게 실행한다
- `mock-gateway/build/libs/mock-gateway.jar`(`./gradlew --offline :mock-gateway:bootJar`)
- 전원을 연결하고 잰다. 측정하는 동안 Gradle 테스트를 돌리지 않는다

## 잴 jar 만들기

jar만으로는 커밋을 알 수 없으므로 `<jar>.commit`을 함께 남긴다. 결과의 `jar_commit`이 이 값이다. 개선 전 jar는 `b68e249`로 만든다.

```bash
git worktree add /tmp/base-5d b68e249
(cd /tmp/base-5d && ./gradlew --offline bootJar)
mkdir -p bench/payment/work
cp /tmp/base-5d/build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/base.jar
git -C /tmp/base-5d rev-parse HEAD > bench/payment/work/base.jar.commit
git worktree remove --force /tmp/base-5d
```

## 실행

저장소 루트에서 돌린다. 측정 명령은 `--jar`와 `--label`(영문, 숫자, `-`, `_`)이 필수이고 `bench/payment/work/results/<label>.json`을 남긴다. 같은 `label`의 앞 결과는 지운다.

```bash
python3 bench/payment/bench.py up
python3 bench/payment/bench.py recover --fault lost --seconds 120 --jar bench/payment/work/base.jar --label base-lost-120
python3 bench/payment/bench.py down
```

| 명령 | 하는 일 | 설계 | 걸리는 시간 |
|---|---|---|---|
| `up` / `down` | `paylab-payment`를 띄운다 / 컨테이너와 볼륨을 지운다 | | `up`은 이미지를 새로 빌드하면 몇 분(재지 않았다) |
| `load --rps 10\|50\|100 [--warm 15] [--seconds 120]` | 프록시 없이 정상 부하 | L-1 | 10초 부하가 85초 |
| `soak` | 100 TPS를 12분 | A-1 | 약 14분(추정) |
| `recover --fault lost\|paused --seconds N [--quiet]` | 20 TPS 20초 → 장애 N초 → 풀고 판정. `--quiet`는 풀기 직전에 부하를 끊는다 | R-1, R-2, R-4, C-1 | 10초 장애가 `paused` 98초, `lost` 113초 |
| `single --seconds N` | 장애 중에 결제 한 건만 보내고 푼다 | R-3 | 10초 장애가 약 70초(추정) |
| `restart` | 100 TPS 10초째에 앱을 `SIGKILL`하고 같은 jar로 다시 띄운다 | R-5 | 87초 |
| `backlog --rows 400` | SQL로 밀린 미확정을 넣고 앱을 띄운다. `NO_RESPONSE`를 읽는 jar(Phase 5d 개선 후)만 된다 | R-6 | 재지 않았다 |
| `slow` | A 요청의 20%만 응답을 3초 늦추고 100 TPS를 60초 | P-1 | 162초 |
| `channel --online 50\|100\|150\|200\|300\|400\|500 --pos 0\|5 --reserved 0\|4 [--delay 100\|300] [--warm 15] [--seconds 120]` | 온라인과 매장을 섞은 부하(아래 "채널 격리 측정") | [Phase 6a](../../docs/superpowers/specs/2026-12-30-phase6a-channel-isolation-design.md) 6.1 | 20초 부하가 82~92초(다른 행과 달리 Phase 6a jar를 배터리 전원에서 잰 값) |
| `audit` | 지금 DB에 검산만 한다. 아무것도 초기화하지 않고 앱이 없어도 된다 | 6.1 | 몇 초 |
| `cancel-kill` | 부분 취소 도중에 앱을 `SIGKILL`하고 다시 띄운 뒤 SQL로 검산한다(아래 "취소 도중 강제 종료") | [Phase 6b](../../docs/superpowers/specs/2027-01-01-phase6b-partial-cancel-design.md) 6.2 | 주문 30건으로 줄인 실행이 약 40초. 300건은 재지 않았다. 결제사에 닿지 못한 취소가 있으면 5분 이상 늘어난다 |
| `outbox-kill`, `order-outage`, `order-cost`, `outbox-blocked` | 주문 반영 실험(아래 "주문 반영 실험") | [Phase 6c](../../docs/superpowers/specs/2027-01-01-phase6c-order-outbox-design.md) 6.3~6.5 | 아래 표 |

걸리는 시간은 개선 전 jar를 Apple M2 Pro에서 한 번씩 돌린 값이다(`single`은 30초 대기를 넣기 전의 37초에 더한 추정). 수집 확인과 알림을 읽기 전의 30초 대기가 들어 있다. 장애가 길거나 확정이 늦으면 판정 대기(최대 10분)와 검산 전의 남은 복구 대기(최대 10분)만큼 늘어난다.

**합격은 결과 맨 위의 `passed` 하나로 본다.** 판정의 `valid`와 `passed`, 검산 통과, `drained`(남은 복구가 10분 안에 끝남)가 모두 맞을 때만 `true`다. 정상 부하(`load`, `soak`)는 알림 여섯 개(`RecoveryStuck`, `RecoveryClaimFailing`, `CircuitOpened`, `AuthorizationFailureRatioHigh`, `PaymentApiSlow`, `ConnectionPoolExhausted`) 가운데 하나라도 `firing` 구간이 있으면 `false`이고, `verdict.failed_reason`과 `verdict.firing_alerts`에 이름이 남는다. `pending`만 있으면 합격이며 `alerts`에 기록만 남는다. 그 밖의 알림(정산 등)과 장애 측정의 알림은 판정에 넣지 않는다. `restart`는 남은 `SENDING`이 모두 확정되는 것, `slow`는 시간 기준 없이 측정이 유효하고 기한 위반이 없는 것이 판정 기준이다. 종료 코드는 `passed`가 `true`면 0, 아니면 1이다. 그래서 개선 전 jar의 C-1처럼 목표에 못 미치는 측정은 결과를 남기고 1로 끝난다. `audit`은 맞으면 0, 어긋나거나 대조할 것이 하나도 없으면 1이다.

## 채널 격리 측정

```bash
python3 bench/payment/bench.py channel --jar bench/payment/work/6a.jar --label on400-pos5-r4 --online 400 --pos 5 --reserved 4
```

| 인자 | 뜻 |
|---|---|
| `--online` | 온라인 도착률(초당). 주문은 `B-<n>` |
| `--pos` | 매장 도착률(초당). 0이면 매장 부하가 없다. 주문은 `P-<n>`이고 `channel`에서만 `POS` 주문 2만 건을 더 넣는다 |
| `--reserved` | 매장 몫. 앱에 `--payment.gateway.resilience.pos-reserved-concurrent-calls`로 넘긴다. 부하를 걸기 전에 지표 `payment_gateway_bulkhead_online_available`이 A·B 모두 `20 − 매장 몫`인지 보고 아니면 멈춘다 |
| `--delay` | 결제사 응답 지연(ms). 100(기본값) 또는 300. 두 채널의 결제가 `mock-delay-<값>` 토큰을 보낸다([Phase 6a](../../docs/superpowers/specs/2026-12-30-phase6a-channel-isolation-design.md) 6.6). 다른 명령은 100이다 |
| `--warm`, `--seconds` | 예열과 본 구간의 길이(초) |

도착률 × 예열(또는 본 구간)의 길이가 미리 넣은 주문(온라인 10만, 매장 1만)과 같거나 넘으면 시작하지 않는다. k6가 한 건 더 보낼 수 있기 때문이다. `--warm`은 0 이상이다. jar에는 Phase 6a의 설정과 지표가 있어야 한다.

결과에는 위의 공통 항목에 더해 다음이 들어간다. **`limit_failures`와 채널별 k6 값은 본 구간의 것이다.** `load.dropped`와 검산(`audit`)은 예열을 포함한다.

| 키 | 내용 |
|---|---|
| `load.online`, `load.pos` | 채널별 `started`, `responses`, `201`·`PAID` 응답의 `p50`·`p95`·`p99`·`max`(ms). `--pos 0`이면 `pos`는 `null` |
| `load.dropped`, `load.k6_exit_code`, `load.interrupted` | 두 채널을 합한 부하의 상태 |
| `limit_failures.ONLINE`, `.POS` | `failed`, `limited`(모든 승인 시도가 `BULKHEAD_FULL`인 실패), `other_failed`, `limited_ratio`(= `limited` ÷ `started`), `failover_paid`(한 번 이상 `BULKHEAD_FULL`을 겪고 `PAID`), `rejected_by_provider`(결제사별 `BULKHEAD_FULL` 시도 수). `--pos 0`이면 `POS`가 없다 |
| `connection_acquire_p95_ms` | 본 구간의 커넥션 획득 시간 p95. 앱의 히스토그램을 본 구간의 첫 요청 때와 `--seconds` 뒤에 읽어 늘어난 만큼으로 계산한다. 어느 한쪽이라도 2초 넘게 늦게 읽었거나 못 읽었거나 버킷이 온전하지 않으면 `null` |
| `connection_acquire_reason` | 위의 값이 `null`인 까닭. `표시를 못 봄`(본 구간의 시작을 모름), `수집 실패`, `늦게 읽음`, `버킷이 온전하지 않음`(비었거나 두 시각의 경계가 다르거나 `+Inf`가 없거나 누적 수가 줄었거나, 이웃한 경계 사이에서 늘어난 수가 늘어난 전체의 1%를 넘게 거꾸로 줄었음. 부하 중의 작은 역전은 정상이라 받는다), `늘어난 것이 없음`. 값이 있으면 `null` |
| `connection_window` | 위의 버킷을 실제로 읽은 두 시각(에포크 초) |
| `connection_pending_max` | 본 구간의 15초 표본 중 커넥션 대기 수의 최댓값. 참고용 |
| `reserved` | 매장 몫 |
| `delay_ms` | 결제사 응답 지연(ms) |

이 명령의 `passed`는 **유효**(`verdict.valid`)와 같다. 유효는 측정이 깨지지 않았다는 뜻이고 목표를 채웠다는 뜻이 아니다. 버려진 요청, 끝나지 않은 요청, 한 채널이 받은 응답 0건(전송에 실패한 코드 0은 응답으로 세지 않는다. 일부만 실패한 것은 무효가 아니다), k6의 비정상 종료, DB의 `FAILED` 결제 수와 k6의 `FAILED` 응답 수의 불일치, 시계 차이 1초 초과, 검산 실패, 남은 복구 미완료, Prometheus 수집 90% 미만이면 무효이고 까닭은 `verdict.invalid_reason`에 남는다. `PAID`가 아닌 응답과 켜진 알림은 과부하의 결과라 `passed`를 바꾸지 않고 기록만 한다. 목표 판정은 여러 회차를 견줘야 하므로 도구가 하지 않는다.

## 취소 도중 강제 종료

```bash
python3 bench/payment/bench.py up
python3 bench/payment/bench.py cancel-kill --jar bench/payment/work/6b.jar --label cancel-kill-1
```

한 번 실행이 한 회차다. jar는 위 "잴 jar 만들기"의 방법으로 재려는 커밋에서 만든 것(부분 취소 API가 있어야 한다)이고, `up`을 먼저 실행해 Mock 이미지를 지금 코드로 만들어 둔다(`./gradlew --offline :mock-gateway:bootJar` 뒤). k6, 프록시, Prometheus는 쓰지 않고 주문 20만 건도 넣지 않는다.

1. 두 Mock 컨테이너를 `BENCH_MOCK_FAULTS=true`로 새로 만들어 취소 장애 주입을 켠다(남은 예약은 비워진다). 이 명령만 켜며, 성공하든 실패하든 `Ctrl-C`·`SIGTERM`으로 끊든 끝날 때 꺼진 상태로 다시 만든다. 다른 측정 명령은 시작할 때 두 Mock의 장애 주입이 꺼져 있는지 확인하고, 켜져 있으면(예: `SIGKILL`로 도구를 죽였다) 멈춘다. `bench.py up`으로 되돌린다. 끝날 때 되돌리기에 실패해도 결과는 남고(`fault_restore_error`, `passed` false) 0이 아닌 코드로 끝난다.
2. `payment_lab`과 Mock의 기록을 비우고, 회원 30명에게 만료가 다른 적립분 2개씩을 운영 API로 적립한 뒤, 품목 3개·쿠폰·포인트를 쓰는 주문 300건을 결제한다.
3. 결제 100건(주문 번호가 3의 배수)의 첫 취소에 결제사가 저장 뒤 3초 늦게 답하도록 예약한다(앱의 응답 제한은 2초).
4. 품목 900개를 동시 10개로 하나씩 취소한다(순서는 고정 seed로 섞는다). 클라이언트가 완료 응답을 받은 품목이 3분의 1을 넘으면 앱을 `kill -9`하고, 진행 중인 취소 건을 DB에서 센 뒤 5초 뒤 다시 띄운다.
5. 답을 못 받았거나 202, 409 `CANCEL_IN_PROGRESS`, 503이면 **같은 키**로, 422 `CANCEL_REJECTED`면 **새 키**로 0.5초 뒤 다시 보낸다. 그 밖의 응답은 실패로 남긴다. 기한은 재시작 뒤 12분이다.
6. 미확정 시도와 대기 중인 작업이 0이 된 뒤 앱을 거치지 않고 SQL로 검산한다.

**통과 기준.** `verdict.failed`에 어긋난 조건의 이름이 남고, 하나라도 있으면 `passed`가 `false`이며 1로 끝난다. 한 회차의 통과이며, 설계의 기준은 3회 모두다.

| `verdict.counts`의 키 | 0이어야 하는 것 |
|---|---|
| `items_without_one_completed`, `payments_not_canceled` | 품목마다 `COMPLETED` 취소가 정확히 1건, 모든 결제가 `CANCELED` |
| `other_status_cancels`, `rejected_cancels`, `not_processed_with_effects` | 나머지 취소 건은 `NOT_PROCESSED`뿐이고 원장·포인트 복원·결제사 취소가 없다. `REJECTED`는 0건(거절은 주입하지 않는다) |
| `over_canceled`, `cancel_sum_mismatch` | 초과 취소가 없고, 결제사의 취소 합 = 앱의 취소 원장 합 = 승인 금액 |
| `leg_canceled_amount_mismatch`, `cancel_record_mismatch`, `provider_record_mismatch` | `payment_leg.canceled_amount`, 취소 건과 취소 품목의 몫, 결제사의 취소 기록이 원장과 맞는다 |
| `completed_without_one_restore`, `member_balance_changed` | `COMPLETED` 취소마다 `RESTORE` 1건, 회원의 잔액이 결제 전과 같다 |
| `parked_tasks`, `unsettled` | 격리된 작업, 미확정 시도와 대기 작업 |
| `completed_without_one_item` | `COMPLETED` 취소 건마다 취소 품목이 정확히 1개(부분 취소가 전체 취소로 처리되지 않았다) |
| `cancel_item_wrong_payment`, `cancel_entry_wrong_payment`, `cancel_attempt_wrong_payment`, `restore_wrong_member`, `restore_lot_wrong_payment` | 취소 품목, 취소 원장, 취소 시도, 복원 원장의 회원, 복원한 적립분이 모두 그 취소 건의 결제에 속한다 |
| `cancel_entry_wrong_attempt` | 취소 원장은 모두 취소 건이 있고, 카드 원장의 `attempt_id`는 그 취소 건의 시도이며 포인트 원장은 비어 있다 |
| `unfinished_items`, `unexpected_responses` | 기한 안에 못 끝낸 품목, 다시 보낼 수 없는 응답(도구의 오류 포함) |
| `missing_delays` | 예약한 지연 수와 기대 수(결제 3건 중 1건)의 차이 |

`compared_cancels`(완료한 취소)와 `compared_provider_cancels`(결제사의 성공한 취소)는 주문 수 × 3과 정확히 같아야 한다(입력의 모든 품목에 카드 몫이 있다). `unknown_delayed_cancels`는 지연을 예약한 결제의 첫 취소 시도 가운데 `UNKNOWN`을 거쳐 확정된 수(`payment_attempt.version`이 2 이상)이며, 0이면 실패다. 0은 응답 지연으로 결과를 모르는 경로를 시험하지 않은 것이다. 죽은 직후 `SENDING`이던 시도(결과의 `sending_at_kill`)는 이 수에서 뺀다. 지연 중에 끊겨 바로 확정되거나, 재시작 뒤 첫 조회가 실패해 `UNKNOWN`을 거치더라도 강제 종료 때문이지 지연의 증거가 아니다. 미확정이 남으면 금액 검산은 하지 않고 "확인하지 못함"으로 실패한다.

`audit` 명령은 카드 단독 결제만 전제하므로 이 실험 뒤의 DB에는 쓰지 않는다.

**무효 회차.** 죽인 순간 진행 중이던 취소 건(`in_progress_at_kill`)이 0이면, 강제 종료까지 가지 못했거나 앱이 스스로 죽었으면(`app_returncode`가 -9가 아니다) `verdict.valid`가 `false`다. 아무것도 시험하지 않은 것이므로 그 회차는 다시 돌린다.

결과에는 `in_progress_at_kill`, `completed_at_kill`, `not_processed`(커밋 뒤 결제사에 닿기 전에 죽어 5분 뒤 미처리로 닫힌 취소), `new_key_resubmissions`(새 키로 다시 보낸 수), `seconds_to_recover_interrupted`(죽는 순간 `IN_PROGRESS`이던 취소 건만의, 재시작해 상태 점검이 성공한 때부터 마지막 확정까지. 하나라도 확정되지 않았으면 `null`)와 그 건들의 최종 상태별 건수 `interrupted_statuses`, `seconds_to_all_done`(같은 시각부터 전체 취소가 끝날 때까지. 완료된 취소가 주문 수 × 3이 아니거나 `IN_PROGRESS`가 남으면 `null`. 재시작 뒤 새로 시작한 취소가 섞여 복구 시간이 아니다). 응답별 건수가 남는다. 두 시간에는 기준이 없다.

### 검산이 어긋남을 잡는지 다시 확인하기

`cancel-kill`이 끝난 뒤 DB가 남아 있을 때(MySQL이 떠 있어야 한다), 트랜잭션 안에서 일부러 어긋나게 하고 검산 조회를 돌린 뒤 되돌린다. **전체 실행(주문 300건, 회원 30명)이 통과한 DB에서만** 바꾸지 않은 상태의 `CRITERIA` 키가 모두 0이다. 상수를 줄여 돌린 DB나 중간에 실패한 DB에서는 그대로 어긋남이 나온다. 여기서 세는 `unknown_delayed_cancels`는 `sending_at_kill`을 빼지 않아 결과 파일의 값보다 클 수 있다.

```bash
python3 - <<'EOF'
import sys
sys.path.insert(0, 'bench/payment')
import cancel_kill, environment
held = environment.lock()
checks = cancel_kill.checks(cancel_kill.ORDERS, cancel_kill.MEMBERS)
body = ';'.join(f"SELECT '{key}', ({query})" for key, query in checks.items())
# 서로 다른 결제의 완료된 취소 두 건(@c1, @c2)과 첫 건의 결제(@p1), 두 건의 시도(@a1, @a2)를 고른다
pick = ("SELECT id, payment_id, attempt_id INTO @c1, @p1, @a1 FROM payment_cancel WHERE card_amount > 0 "
        "AND status = 'COMPLETED' ORDER BY id LIMIT 1; SELECT id, attempt_id INTO @c2, @a2 FROM payment_cancel "
        "WHERE card_amount > 0 AND status = 'COMPLETED' AND payment_id <> @p1 ORDER BY id LIMIT 1; ")
for mutation in (
        "DO 0",
        "UPDATE point_account SET balance = balance + 1 LIMIT 1",
        "DELETE FROM mockpg.mock_cancellation WHERE status = 'CANCELED' LIMIT 1",
        "UPDATE payment_attempt SET version = 1 WHERE operation = 'CANCEL'",
        # cancel_item_wrong_payment
        pick + "SELECT l.id INTO @l FROM payment_quote_line l JOIN payment_quote q ON q.id = l.quote_id "
        "WHERE q.payment_id <> @p1 LIMIT 1; "
        "UPDATE payment_cancel_item SET completed_line_id = NULL, quote_line_id = @l WHERE cancel_id = @c1",
        # cancel_entry_wrong_payment
        pick + "SELECT id INTO @e1 FROM payment_entry WHERE cancel_id = @c1 AND attempt_id IS NOT NULL; "
        "SELECT id INTO @e2 FROM payment_entry WHERE cancel_id = @c2 AND attempt_id IS NOT NULL; "
        "UPDATE payment_entry SET cancel_id = IF(id = @e1, @c2, @c1) WHERE id IN (@e1, @e2)",
        # cancel_attempt_wrong_payment
        pick + "UPDATE payment_cancel SET attempt_id = NULL WHERE id IN (@c1, @c2); "
        "UPDATE payment_cancel SET attempt_id = @a2 WHERE id = @c1; "
        "UPDATE payment_cancel SET attempt_id = @a1 WHERE id = @c2",
        # restore_wrong_member
        "UPDATE point_ledger SET member_id = member_id % 3 + 1 WHERE action = 'RESTORE' ORDER BY id LIMIT 1",
        # restore_lot_wrong_payment
        pick + "SELECT rl.id INTO @rl FROM point_reservation_lot rl "
        "JOIN point_reservation v ON v.id = rl.reservation_id JOIN payment_leg g ON g.id = v.leg_id "
        "WHERE g.payment_id <> @p1 LIMIT 1; "
        "UPDATE point_restore_lot SET reservation_lot_id = @rl WHERE cancel_id = @c1 LIMIT 1",
        # completed_without_one_item
        pick + "SELECT l.id INTO @l FROM payment_quote_line l JOIN payment_quote q ON q.id = l.quote_id "
        "WHERE q.payment_id = @p1 AND l.id NOT IN "
        "(SELECT quote_line_id FROM payment_cancel_item WHERE cancel_id = @c1) LIMIT 1; "
        "INSERT INTO payment_cancel_item (cancel_id, quote_line_id) VALUES (@c1, @l)",
        # cancel_entry_wrong_attempt: 카드 취소 원장의 시도를 NULL로
        pick + "UPDATE payment_entry SET attempt_id = NULL WHERE cancel_id = @c1 AND attempt_id IS NOT NULL",
        # cancel_entry_wrong_attempt: 카드 취소 원장이 다른 취소의 시도를 가리키게
        pick + "UPDATE payment_entry SET attempt_id = @a2 WHERE cancel_id = @c1 AND attempt_id IS NOT NULL"):
    found = dict(environment.sql(f'BEGIN; {mutation}; {body}; ROLLBACK;'))
    print({key: value for key, value in found.items() if key not in cancel_kill.CRITERIA or value != '0'})
EOF
```

출력은 한 줄씩 위 순서이며, 대조 수(`compared_*`, `unknown_delayed_cancels`)와 어긋난 키만 보인다. 첫 줄은 어긋난 키가 없고, 차례로 `member_balance_changed`, `cancel_sum_mismatch`·`provider_record_mismatch`, `unknown_delayed_cancels` 0, `cancel_item_wrong_payment`, `cancel_entry_wrong_payment`, `cancel_attempt_wrong_payment`, `restore_wrong_member`, `restore_lot_wrong_payment`, `completed_without_one_item`, `cancel_entry_wrong_attempt`(NULL), `cancel_entry_wrong_attempt`(다른 시도)가 나와야 한다(함께 어긋나는 다른 키도 있다).

## 주문 반영 실험

결제 앱과 주문 서비스(`order-service`)를 함께 띄우고, 앱을 거치지 않고 두 DB를 SQL로 맞춘다. 주문 서비스는 호스트 프로세스(18070, 힙 1GB. 없는 주문의 조회가 404이면 준비)이고 DB는 같은 MySQL의 `order_lab`(root)이다. k6는 부하 명령에만 쓰고 Prometheus는 쓰지 않는다.

```bash
./gradlew --offline :bootJar :order-service:bootJar :mock-gateway:bootJar
cp build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/outbox.jar
cp order-service/build/libs/order-service.jar bench/payment/work/order-service.jar
for j in outbox order-service; do git rev-parse HEAD > bench/payment/work/$j.jar.commit; done
python3 bench/payment/bench.py up
python3 bench/payment/bench.py outbox-kill --mode outbox --jar bench/payment/work/outbox.jar \
  --order-jar bench/payment/work/order-service.jar --label kill-outbox-1
```

jar는 셋이다. **전**(`before`)은 주문 반영이 없는 6b의 `c5d9f02`, **직접 전송**(`direct`)은 커밋 직후 한 번 보내는 `a771533`, **Outbox**(`outbox`)는 지금 코드다. 앞의 둘은 "잴 jar 만들기"의 방법으로 그 커밋에서 만든다.

1차 측정은 `a771533` 그대로의 jar를 썼다. 2차 측정(결과 문서의 값)의 직접 전송 jar에는 1차에서 찾은 경합의 수정(`aa109e3`의 앱 코드)을 얹었다. 비교 대상에만 결함이 남지 않게 하려는 것이다.

```bash
git worktree add --detach /tmp/payment-lab-direct a771533
git diff aa109e3~1 aa109e3 -- src/main | git -C /tmp/payment-lab-direct apply
(cd /tmp/payment-lab-direct && ./gradlew :bootJar)
cp /tmp/payment-lab-direct/build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/direct-fixed.jar
echo "$(git rev-parse a771533) + aa109e3의 src/main" > bench/payment/work/direct-fixed.jar.commit
git worktree remove --force /tmp/payment-lab-direct
```

바뀐 파일이 컨트롤러 3개(8줄)뿐이고 jar에 `DirectDelivery`가 들어 있으면 같은 조건이다.

| 명령 | `--mode` | 하는 일 | 설계의 값(바꾸는 인자) | 한 회차 |
|---|---|---|---|---|
| `outbox-kill` | `direct`, `outbox` | `cancel-kill`과 같은 강제 종료. 주문은 주문 서비스 API로 만들고, 이벤트는 `OrderProxy`(18094, 응답 200ms 지연)를 거친다 | 주문 300건(`--orders`) | `outbox` 103초(잰 값), `direct` 약 140초(추정, 60초 대기 포함) |
| `order-outage` | `direct`, `outbox` | 온라인 초당 100건. 본 구간 30초에 주문 서비스를 `SIGKILL`하고 30초 뒤 다시 띄운다 | `--rps 100 --warm 30 --seconds 120 --kill-at 30 --down 30` | `outbox` 약 170초, `direct` 약 230초(추정) |
| `order-cost` | `before`, `outbox` | 같은 부하를 중단 없이 건다 | `--rps 100 --warm 30 --seconds 120` | 약 170초(추정) |
| `outbox-blocked` | 없음(`--jar`, `--label`만) | 앞 이벤트가 `PARKED`인 뒤 이벤트를 쌓고 선점 후보 조회의 시간을 잰다. 합격 기준은 없다. 후보가 10건이 아니면 실패한다 | `--counts 0 1000 10000 --repeats 21` | 8초(잰 값) |

**설계의 값과 다르게 돌린 회차는 합격이 아니다.** `verdict.non_design`에 바꾼 값이 남고 `passed`는 `false`(직접 전송은 `null`)다. `verdict.failed`의 첫 줄이 그 까닭이며, 이 한 줄뿐이면 기준은 모두 채운 것이다.

**직접 전송에는 합격 기준이 없다.** `passed`와 `verdict.passed`가 `null`이고, 어긋난 수는 `order_audit`(부하 실험은 `unreflected_payments`도)에 그대로 남는다. 회차가 성립하면(`verdict.valid`) 0으로 끝난다.

**무효 회차.** 아래면 `verdict.valid`가 `false`이고 까닭이 `verdict.failed`에 남는다(직접 전송도 같다).

- 부하 실험의 `direct`, `outbox`에서 `event_counts.facts`(등록 식별자가 있는 완료 결제)가 0이거나, 완료 결제 수(`paid_payments`, 예열 포함)와 다르거나, 본 구간의 201 `PAID`보다 적다. `outbox`는 `outbox_events`도 같아야 한다.
- `direct`인데 회차 뒤 `outbox_event`에 행이 있거나 `outbox`인데 비어 있다(`outbox-kill`도 같다). 앱이 뜬 뒤 `outbox_event` 표가 `before`에 있거나 나머지에 없으면 결과를 남기지 않고 바로 멈춘다.
- `order-outage`의 `outbox`에서 `backlog.at_ready`가 0이다(중단이 밀림을 만들지 못했다).
- `outbox-kill`에서 프록시가 받은 요청이 없거나, 죽이기 전에 2xx로 답한 요청이 없다.
- `order-outage`의 `direct`에서 본 구간 시작부터 죽이기 2초 전까지 완료된 결제 가운데 죽이기 전에 받은 것이 90% 미만이거나 0이다(`delivered_before_kill`).

**검산(`order_audit`).** 값은 어긋난 수라 모두 0이어야 한다. 확정 사실은 완료한 결제(순번 1)와 `COMPLETED` 취소(순번 2부터)다.

| 키 | 뜻 | 보는 곳 |
|---|---|---|
| `missing_events`, `excess_events` | 확정 사실과 `inbox_event`를 등록 식별자·순번으로 맞춘 누락과 초과 | 모두 |
| `order_status_mismatch`, `canceled_amount_mismatch`, `item_mismatch` | 주문의 상태·결제 ID, 취소 누적액, 품목의 취소 표시가 결제와 다름 | 모두 |
| `orders_not_canceled`, `items_not_canceled`, `amount_not_full`, `sequence_mismatch` | 주문이 모두 `CANCELED`, 품목 모두 취소, 누적액 = 금액, 주문마다 순번 1~4 | `outbox-kill` |
| `outbox_not_sent_count`, `inbox_count` | `SENT` 이벤트와 수신 기록이 각각 주문 수 × 4 | `outbox-kill`의 `outbox` |
| `event_id_mismatch`, `outbox_pending`, `outbox_parked` | 두 표의 이벤트 ID가 일대일, 남은 `PENDING`과 `PARKED` | `outbox` |

직접 전송은 `outbox_event`에 쓰지 않으므로 아래 두 행의 키가 없다.

**강제 종료의 유효 조건(`outbox`).** `kill_states.before_send`(다시 띄우기 전에 `PENDING`이고 프록시가 받은 적이 없음)와 `applied_before_mark`(`PENDING`이고 주문 서비스가 죽이기 전에 2xx로 답함)가 모두 1 이상이어야 한다. 기준 시각은 `SIGKILL`을 보내기 직전에 적은 `kill_sent_at`이다. 6b 검산의 결과는 `payment_side`에 남는다. 모든 취소가 끝난 뒤 `outbox`는 `PENDING`이 0이 될 때까지(재시작 뒤 720초가 상한), `direct`는 마지막 확정 뒤 60초까지 기다려 맞춘다.

**부하 실험의 결과.**

| 키 | 내용 |
|---|---|
| `load` | 본 구간의 응답과 지연. 유효 판정은 `load` 명령과 같다(버려진 요청, 끝나지 않은 요청, k6의 비정상 종료) |
| `outage_p95_ms`, `outage_samples`, `killed_at`, `ready_at`, `outage_seconds` | `order-outage`만. 중단 구간은 죽인 때부터 주문 서비스가 다시 응답한 때(0.5초 간격으로 확인)까지다. p95는 그 안에 응답을 받은 201 `PAID` 표본(`work/<label>.k6.csv`)으로 구한다 |
| `backlog` | `order-outage`의 `outbox`만. 준비되기 전에 만든 이벤트 가운데 `SENT`가 아닌 수(`at_ready`)가 처음 0이 되기까지의 `seconds`. 부하가 끝나고 120초까지 `SENT`가 되지 못한 것이 있으면 `unresolved`와 `remaining` |
| `unreflected_payments`, `reflected_after_seconds` | 주문에 반영되지 않은 결제 수. `outbox`는 부하가 끝나고 120초, `direct`는 60초까지 주문 서비스가 받은 것(`inbox_event.received_at`)만 반영으로 센다. `reflected_after_seconds`는 `outbox`에서 부하가 끝난 뒤 마지막으로 받기까지의 초다 |
| `late_events` | 위 기한을 넘겨 받은 이벤트 수 |
| `connections` | 본 구간에서 늘어난 커넥션 대여 수(`borrowed`, 요청당 `borrowed_per_request`)와 획득 p95. 전송 작업자가 빌린 것도 들어 있다 |
| `delivery_lag` | `outbox`만. 본 구간이 시작한 뒤 만든 이벤트의 `outbox_event.created_at`부터 `inbox_event.received_at`까지의 p50, p95(ms) |

`passed`의 조건은 이렇다. `order-outage`의 `outbox`는 본 구간의 응답이 모두 201 `PAID`, 본 구간 전체와 중단 구간의 p95가 각각 500ms 이하, 부하가 끝나고 120초 안에 모두 반영이고 두 DB의 검산이 맞아야 한다. `order-cost`는 모두 201 `PAID`(`outbox`는 반영과 검산까지)이며, **전과 Outbox의 p95 비교(1.2배 이하)는 3회씩의 중앙값이라 도구가 판정하지 않는다.** 두 명령 모두 결제 쪽 검산과 남은 복구 완료가 필요하다.

### 검산이 어긋남을 잡는지 다시 확인하기

`outbox-kill --mode outbox --orders 30`처럼 작은 회차를 통과시킨 DB에서, 트랜잭션 안에서 어긋나게 하고 검산한 뒤 되돌린다. `orders`는 그 회차의 주문 수로 맞춘다.

```bash
python3 - <<'EOF'
import sys
sys.path.insert(0, 'bench/payment')
import environment, order_outbox
held = environment.lock()
statements = order_outbox.audit_statements(orders=30, outbox=True)
for mutation in (
        'DO 0',
        'DELETE FROM order_lab.inbox_event ORDER BY id LIMIT 1',
        "UPDATE order_lab.orders SET status = 'PAID', canceled_amount = 0 ORDER BY id LIMIT 1",
        "UPDATE order_lab.orders SET status = 'PARTIALLY_CANCELED', canceled_amount = amount - 1 ORDER BY id LIMIT 1",
        'UPDATE order_lab.order_item SET canceled_at = NULL ORDER BY id LIMIT 1',
        "UPDATE payment_lab.outbox_event SET state = 'PENDING', sent_at = NULL ORDER BY id LIMIT 1",
        'UPDATE order_lab.inbox_event SET event_id = UUID() ORDER BY id LIMIT 1'):
    rows = environment.sql(f'START TRANSACTION; {mutation}; {order_outbox.audit_sql(statements)} ROLLBACK;', 'mysql')
    print(mutation, {key: int(value) for key, value in rows if value != '0'})
print('되돌린 뒤', {key: value for key, value in order_outbox.run_audit(statements).items() if value})
EOF
```

첫 줄과 마지막 줄은 비어 있고, 나머지 여섯 줄은 모두 어긋난 키가 있어야 한다.

## 만들고 지우는 것

- compose 프로젝트 `paylab-payment`: MySQL(13306), Mock A·B(18091·18092), Prometheus(19090), 볼륨 `paylab-payment_payment-data`, Mock 이미지. 개발용 compose와 5c의 `paylab-bench`는 건드리지 않는다. `down`은 컨테이너와 볼륨을 지우고 이미지는 남긴다.
- **측정 명령은 시작할 때 `payment_lab` DB를 새로 만들고 두 Mock의 승인·취소 기록을 비운 뒤 주문 20만 건을 넣는다(`cancel-kill`은 주문 300건만 넣는다).** 앞 측정의 DB를 더 보려면 다음 측정 전에 본다.
- Prometheus는 측정마다 컨테이너를 새로 만든다. 저장소는 tmpfs다.
- 앱(18080, 관리 18081, 힙 2GB)과 프록시(18093)는 `127.0.0.1`에만 열어 명령마다 띄우고 끝낼 때 내린다. 측정하는 동안 `caffeinate`로 잠들지 않게 한다.
- 주문 반영 실험: 시작할 때 `order_lab`도 지운다. 주문 서비스(18070)와 `OrderProxy`(18094)는 명령마다 띄우고 내린다. 비밀값은 측정 전용의 고정값이고 호출 방향마다 다르다.
- 앱에는 셸의 `PAYMENT_*`, `ORDER_*`, `SPRING_*`, `SERVER_*`, `MANAGEMENT_*` 환경 변수를 물려주지 않는다(모든 명령).
- `bench/payment/work/`(커밋하지 않는다): jar, 결과, label마다의 앱·주문 서비스·k6·프록시 로그와 k6의 CSV(`order-outage`, 회차마다 수십 MB).
- `~/.cache/paylab-bench/lock`: 5c 도구와 같이 쓰는 잠금 파일. 두 도구는 동시에 돌지 않는다.
- MySQL 데이터 디스크의 여유가 10GB 미만이면 측정을 시작하지 않는다.

## 프록시가 하는 일

`Proxy.java`는 결제사 A 앞에 선다(`load`, `soak`, `channel`은 거치지 않는다). 상태 코드, 본문, `Content-Type`을 그대로 전달한다.

| 모드 | 동작 |
|---|---|
| `pass` | 그대로 전달한다 |
| `drop` | 결제사에 전달해 답까지 받은 뒤 클라이언트에는 아무것도 보내지 않는다(120초 뒤 연결만 닫는다). 모드를 바꿔도 이때 받은 요청에는 답하지 않는다 |
| `slow` | **요청마다** 20% 확률로 답을 3초 늦춘다 |

`POST /__mode?name=…`은 모드를 바꾸고 바뀐 시각(에포크 마이크로초)을 돌려주며, `GET /__stats`는 모드별 요청 수와 늦춘 수를 준다. `--fault paused`는 프록시가 아니라 `docker compose pause mock-a`로 만든다.

`OrderProxy.java`는 결제 앱과 주문 서비스 사이에 선다(`outbox-kill`만). 본문과 `Content-Type`, `X-Service-Token`을 전달하고 주문 서비스의 답을 200ms 붙들었다가 돌려준다. 요청마다 `receivedAt`, `answeredAt`·`status`, `returnedAt`(에포크 마이크로초)을 값이 생길 때마다 한 줄씩 `work/<label>.order-proxy.log`에 남긴다.

## 결과와 판정

`results/<label>.json`에는 명령과 인자, 환경(하드웨어, Docker, MySQL, k6, 힙, jar의 SHA-256과 커밋, 도구의 커밋), 시작할 때의 `payment` 행 수, 호스트와 MySQL 컨테이너의 시계 차이, k6 요약, 판정, 검산, 복구 적체의 최댓값, 회로 전이, 알림 구간과 알림 식의 최댓값이 들어간다.

- 장애가 실제로 걸리지 않았으면(`lost`·`single`은 프록시가 버린 요청 0건, `slow`는 늦춘 요청 0건) 무효다.
- `not_sent`는 판정을 고정한 때의 값이다. 남은 복구를 기다린 뒤에 본 값은 `not_sent_after_drain`, `without_result_seconds_after_drain`이다.
- 버려진 요청이 있거나, 응답이 0건이거나, k6가 비정상 종료했거나(`SIGINT`로 끊은 것은 제외), 시계가 1초 넘게 다르면 무효다.
- 부하를 끊지 않고 끝까지 기다리는 측정(`load`, `soak`, `slow`, `channel`)은 본 구간에서 보낸 요청 수(`load.started`, `channel`은 `load.online.started`와 `load.pos.started`를 채널별로)와 응답 합계가 다르면 끝나지 않은 요청이 있는 것이라 무효다. 부하를 `SIGINT`로 끊는 측정(`recover`, `restart`)은 처리 중인 요청이 남는 것이 정상이라 이 기준을 적용하지 않고 수만 남긴다.
- 판정의 확정 시각은 상한(10분)까지의 것만 쓴다. 그보다 나중에 확정된 것은 미확정으로 센다.
- 어느 명령이든 남은 복구를 기다린 뒤에 검산한다. 판정값은 기다리기 전에 고정한 것이다.
- 검산은 앱 승인 원장과 Mock `APPROVED` 기록의 양방향 일대일(결제사, 요청 ID, 거래 ID, 금액), 원장의 `leg_id`와 그 시도의 `leg_id`가 같은지, PAID 결제와 승인 원장의 일대일, 결제당 결제사 승인 하나, 남은 미확정 0건을 본다.
- `backlog`는 앞당긴 때부터 모두 확정될 때까지가 30초 이내여야 한다. 비교는 반올림 전 값(마이크로초)으로 하고 `pull_to_done_seconds`만 밀리초로 반올림해 적는다. 앞당긴 시각은 앱 로그의 밀리초 단위라 `pull_to_done_seconds`가 최대 1ms 길게 나온다(불합격 쪽).
- 확정되지 않은 것이 남으면 `verdict.p95`와 `max`는 `null`이고, 확정된 것만의 값은 `resolved_p95`, `resolved_max`다.
- 결제사에 보내지 않고 끝난 시도(`CIRCUIT_OPEN`, `BULKHEAD_FULL`, `CONNECT_FAILED`)는 분모와 기한 위반에서 빼고 `not_sent`로 센다.
- Prometheus가 앱을 수집하는 것(`up == 1`)을 확인하고 부하를 건다. 60초 안에 안 되면 시작하지 않는다. 구간의 수집 성공이 기대(구간 ÷ 15초, 앱이 내려가 있던 시간 제외)의 90%보다 적으면 `alerts.valid`가 `false`다. `load`, `soak`, `channel`은 이때 측정 전체가 무효이고 다른 명령은 알림만 무효다.
- 복구 시간은 DB의 시도 확정 시각에서 "장애를 푼 시각과 Mock이 기록한 시각 중 늦은 쪽"을 뺀 값이다. `paused`는 풀리는 순간을 알 수 없어 `unpause` 명령 직전 시각을 쓴다(실제보다 길게 나오는 쪽).
- `restart`처럼 앱이 내려간 구간이 있거나 1분이 안 되는 측정은 Prometheus의 수집이 몇 번뿐이라 알림 수치를 근거로 쓰지 않는다.

## 단위 테스트

```bash
cd bench/payment && python3 -m unittest -v
```

Docker 없이 돈다. 프록시 테스트만 Java 21이 필요하다.
