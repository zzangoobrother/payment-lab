# Phase 5d 결제 부하와 복구 시간 측정 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 결제사 장애가 5분 이어져도, 결제사에 결과가 있는 미확정 거래의 95% 이상을 결제사가 살아난 뒤 1분 안에 확정하고, 이것과 100 TPS의 p95를 실제 앱과 DB로 증명한다.

**Architecture:** 복구 작업자를 결제사마다 한 줄로 나눈다. 루프는 자기 결제사가 답하는지를 기억하다가, 의심스러우면 30초마다 한 건만 정찰하고, 살아나면 응답 없음으로 밀린 조회를 앞당긴다. 측정 도구(`bench/payment`)를 먼저 만들어 개선 전후 jar를 같은 장애로 잰다.

**Tech Stack:** Java 21, Spring Boot 4.2.0, Hibernate, Resilience4j, MySQL 9.7, Testcontainers, JUnit 5, AssertJ, Mockito. 측정 도구는 Python 3 표준 라이브러리, k6 v2.1.0, Docker Compose, Prometheus v3.13.1.

**Spec:** `docs/superpowers/specs/2026-12-27-phase5d-load-recovery-design.md`(이하 "설계", 커밋 `6a3cc45`). 각 Task는 표시한 절을 함께 읽는다. L-n, R-n, P-n, C-n, A-n, U-n은 설계 6.4의 번호다.

## Global Constraints

- 새 실행 의존성과 DB 마이그레이션을 더하지 않는다. Mock은 바꾸지 않는다. 결제 경로(TX1 → 호출 → TX2)와 동시 호출 20개, 응답 제한 2초, 회로 설정을 바꾸지 않는다.
- 조회 간격 5초 → 15초 → 1분 → 5분(±20%)을 바꾸지 않는다. 승인을 다시 보내지 않고, 기록 없는 거래를 기한 전에 확정하지 않는다.
- 외부 호출은 트랜잭션 밖이다. 잠금 순서는 Payment → Leg → Attempt → 작업이다. 선점과 앞당기기는 `recovery_task` 행만 잠근다. `payment_attempt`와 조인한 `FOR UPDATE`나 `UPDATE`를 쓰지 않는다.
- 결제사 하나에 대한 복구 호출은 인스턴스마다 한 번에 하나다.
- 결제사 이름은 바이트로 비교한다. SQL에는 `a.provider = ? AND a.provider COLLATE utf8mb4_0900_bin = ?`를 쓴다.
- 시각은 주입된 `Clock`으로 읽는다. `System.nanoTime()`이나 고정 sleep을 앱 코드와 테스트의 시간 판단에 쓰지 않는다(측정 도구의 관측 폴링은 예외).
- 조회 실패의 사유 문자열은 바꾸지 않는다. `payment.gateway.calls`의 라벨이다.
- 로그에는 결제사 이름, ID, 건수, 예외 클래스 이름만 남긴다. 예외 메시지, 금액, 외부 거래 ID는 남기지 않는다.
- **기존 테스트 수정 원칙:** 허용하는 것은 (1) 생성자 인자 맞추기, (2) `HttpPaymentGatewayTest`에서 실제 타임아웃·통신 오류·5xx를 만드는 단언(449, 472, 475, 608, 743, 771, 981행 부근)의 종류를 `NO_RESPONSE`로 바꾸기. 사유 문자열은 그대로다, (3) `ClaimMetricsTest`가 지표를 찾을 때 `provider` 라벨을 주고 `failed`·`succeeded`에 결제사를 넘기기, `RecoveryWorkerRegistrationTest`의 익명 처리기에 `signal`을 더하기, (4) `RecoverySchedulerTest`·`RecoverySchedulerDisabledTest`가 바뀐 빈을 찾게 하기다. 그 밖의 기대값이 깨지면 고치지 말고 멈추고 보고한다.
- 측정 도구는 자기 compose 프로젝트(`paylab-payment`)만 만들고 지운다. 개발용 컨테이너, 볼륨, 포트(3306, 8080, 8081, 8091, 8092, 9090, 3000)를 쓰지 않는다. 측정하는 동안 Gradle 테스트를 돌리지 않는다.
- 추정값에는 추정이라고 적는다. 목표를 채우지 못하면 조건이나 목표를 바꾸지 말고 수치와 함께 보고한다.
- 테스트는 `./gradlew --offline`로 돌린다. Task 안에서는 `--tests` 필터로, Task 2~4의 끝에서는 전체를 한 번 돌린다. 두 모듈은 한 명령에서 나란히 돌린다.

  ```bash
  # <scratchpad>/heap.init.gradle.kts : allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
  caffeinate -is ./gradlew --offline --parallel -I <scratchpad>/heap.init.gradle.kts :mock-gateway:test --rerun :test --rerun
  ```

  실행 뒤 `build/test-results/test/*.xml`의 `tests`·`failures`·`errors` 합을 적는다. 알려진 간헐 실패(`OpsPointApiTest.concurrentSameEarnRefDifferentNewMembersIs201And409`)는 그 테스트만 다시 돌려 확인하고 보고에 적는다.
- 주석·커밋·문서는 한국어, 이름은 영어. 커밋 메시지 끝에 `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`을 붙인다.

## Review Focus

설계의 완료 조건이 직접 묻지 않지만 겪기 쉬운 것. 각 줄의 테스트는 괄호의 Task에 있다.

1. 루프 안에서 예상 못 한 예외가 한 번 남: 그 결제사의 복구가 영영 멈추지 않고 다음 실행이 돈다. (Task 4)
2. 밀린 작업이 많아 쉬지 않고 잇는 중에 앱이 내려감: 루프가 이어 달리기를 멈추고 컨텍스트가 바로 닫힌다. (Task 4)
3. 앞의 후보 수십 건을 다른 트랜잭션이 모두 잠그고 있음: 빈손으로 돌아가지 않고 그 뒤의 작업을 선점한다. (Task 3)
4. 기동했는데 밀린 작업이 하나도 없음: 의심 상태라도 결제사를 부르지 않고 오류나 반복 로그가 없다. (Task 3)
5. 운영자가 `outcome=NO_RESPONSE`로 작업을 찾고 재시도함: 목록에 나오고 재시도가 지금처럼 동작한다. (Task 2)

## File Structure

앱 경로는 `src/main/java/com/paymentlab/`, 테스트는 `src/test/java/com/paymentlab/`이다.

| 파일 | 책임 | Task |
|---|---|---|
| `bench/payment/compose.yml`, `prometheus.yml`, `Proxy.java`, `load.js`, `bench.py`, `environment.py`, `faults.py`, `measure.py`, `audit.py`, `test_bench.py`, `README.md` (새) | 측정 도구. 환경, 장애 프록시, 부하, 명령, 앱·DB·잠금, 장애와 대상 고정, 판정과 알림 수집, 검산, 단위 테스트, 사용법 | 1 |
| `gateway/port/InquiryFailure.java` (새), `InquiryResult.java`, `CancellationInquiryResult.java`, `gateway/adapter/HttpPaymentGateway.java` | 조회 실패의 종류 | 2 |
| `recovery/domain/RecoveryOutcome.java`, `RecoveryTask.java`, `recovery/application/RecoveryApplier.java`, `CancellationRecoveryApplier.java` | `NO_RESPONSE` 저장, 답이 온 뒤의 간격 | 2 |
| `recovery/application/ProviderSignal.java`, `ProviderHealth.java` (새) | 결제사의 상태와 확인 시각 | 3 |
| `recovery/application/RecoveryHandler.java`와 구현 셋, `RecoveryClaimer.java`, `RecoveryWorker.java`, `ClaimedTask.java`, `ClaimMetrics.java`, `RecoveryProperties.java`, `recovery/infrastructure/RecoveryTaskRepository.java`, `gateway/adapter/ProviderReferenceGuard.java` | 결제사별 선점, 정찰, 지표 라벨, 기동 점검 | 3 |
| `recovery/application/RecoveryPuller.java`, `recovery/worker/RecoveryLoop.java` (새), `recovery/worker/RecoveryScheduler.java`, `RecoverySchedulingConfig.java` | 앞당기기, 루프, 스레드 | 4 |
| `monitoring/prometheus/rules/*`, `tests/*`, `docs/performance/phase5d-payment-load-recovery.md` (새), `docs/spec/decisions.md`, `README.md` | 알림 수치, 결과와 결정 | 5 |

---

### Task 1: 측정 도구와 개선 전 수치

설계 6.1~6.3, 6.5의 1. 이 Task는 앱 코드를 바꾸지 않는다.

**Files:**
- Create: 위 표의 `bench/payment/*`
- Modify: `.gitignore`(`bench/payment/work/`)
- Test: `bench/payment/test_bench.py`(`python3 -m unittest`)

**Interfaces:**
- Consumes: `bench/settlement/environment.py`는 본보기로만 읽고 고치지 않는다. 잠금 파일은 같은 경로(`~/.cache/paylab-bench/lock`)를 같은 방식(`flock`)으로 잡는다.
- Produces: 아래 명령. Task 5가 쓴다. 모두 저장소 루트에서 `python3 bench/payment/bench.py <명령>`으로 돌리고, 측정 명령은 `--jar`와 `--label`이 필수이며 `work/results/<label>.json`을 남긴다.

| 명령 | 하는 일 | 설계 |
|---|---|---|
| `up` / `down` | `paylab-payment`를 띄운다 / 컨테이너와 볼륨을 지운다 | |
| `load --rps 10\|50\|100 [--warm 15] [--seconds 120]` | 프록시 없이 정상 부하 | L-1 |
| `soak` | 100 TPS를 12분. 나머지는 `load`와 같다 | A-1 |
| `recover --fault lost\|paused --seconds N [--quiet]` | 20 TPS 20초 → 장애 N초 → 풀고 판정. `--quiet`는 장애를 풀기 직전에 부하를 끊는다 | R-1, R-2, R-4, C-1 |
| `single --seconds 300` | 장애 중에 결제 한 건만 보내고 푼다 | R-3 |
| `restart` | 100 TPS 10초째에 앱을 `SIGKILL`하고 같은 jar로 다시 띄운다 | R-5 |
| `backlog --rows 400` | SQL로 밀린 미확정을 넣고 앱을 띄운다 | R-6 |
| `slow` | A 요청의 20%만 응답을 3초 늦추고 100 TPS를 60초 | P-1 |
| `audit` | 지금 DB에 검산만 한다. 아무것도 초기화하지 않는다. 앱이 떠 있지 않아도 된다. 맞으면 0, 어긋나면 그 행을 보이고 1로 끝난다. `--jar`와 `--label`은 받지 않는다 | 6.1 |

환경과 고정값:

| 항목 | 값 |
|---|---|
| MySQL / Mock A / Mock B / Prometheus | `127.0.0.1`의 13306 / 18091 / 18092 / 19090. 앞의 셋은 5c의 compose와 같은 설정이다 |
| 앱 / 관리 포트 | 18080 / 18081. 토큰은 `bench`, `bench-on`, `bench-pos`. 힙 2GB. `--spring.profiles.active=local` |
| 프록시 | 호스트의 18093 → 18091. A의 `base-url`만 프록시로 바꾼다. `load`와 `soak`은 거치지 않는다 |
| 결제 요청 | 카드 단독 10,000원, `ONLINE`, 회원 1, `authToken = mock-delay-100`. 주문은 미리 SQL로 20만 건 넣는다 |
| Prometheus | 측정마다 컨테이너를 새로 만든다(저장소를 볼륨에 두지 않는다). 규칙은 `monitoring/prometheus/rules`를 읽기 전용으로 건다. 작업 이름은 `payment-lab`, 수집 대상은 `host.docker.internal:18081`, 수집·평가 간격은 운영 설정과 같은 15초 |

프록시(`Proxy.java`, Java 21 단일 파일, JDK만 사용, 가상 스레드):

- `POST /__mode?name=pass|drop|slow`로 바꾸고, 응답으로 **바뀐 순간의 호스트 시각**(에포크 마이크로초)을 준다. 바뀐 뒤에 들어온 요청부터 새 모드다. `GET /__stats`가 모드별 요청 수와 실제로 늦춘 수를 준다. 이 두 경로는 결제사로 보내지 않는다.
- `pass`: 그대로 전달한다. `drop`: 결제사에 전달해 답까지 받은 뒤 클라이언트에는 아무것도 보내지 않는다. 그때 들어와 있던 요청은 모드를 바꿔도 끝까지 답하지 않는다. `slow`: **요청마다** 20% 확률로 답을 3초 늦춘다.
- 상태 코드, 본문, `Content-Type`을 그대로 전달한다.

`work/results/<label>.json`에는 명령과 인자, jar의 SHA-256과 커밋, 도구의 커밋, 하드웨어·Docker·MySQL·k6 버전, 시작할 때의 `payment` 행 수, 호스트와 MySQL 컨테이너의 시계 차이, k6 요약(상태 코드와 결제 상태별 건수 포함), 복구 판정, 검산, 알림 기록을 담는다.

- [ ] **Step 1: 실패하는 단위 테스트를 쓴다.** Docker 없이 도는 순수 함수만 본다.

```python
class RecoveryTest(unittest.TestCase):
    # 시도: (id, 확정 시각 또는 None), 기록: {id: (상태, 기록 시각)}. 시각은 초
    def test_clock_starts_at_the_later_of_release_and_record(self):
        result = measure.judge(released=100.0, attempts=[(1, 130.0), (2, 170.0)],
                               records={1: ('APPROVED', 50.0), 2: ('DECLINED', 120.0)}, minimum=1)
        self.assertEqual(result['seconds'], [30.0, 50.0])
        self.assertEqual((result['with_result'], result['within_60']), (2, 2))

    def test_not_processed_and_missing_are_counted_apart(self):
        result = measure.judge(released=0.0, attempts=[(1, 10.0), (2, 400.0), (3, 410.0)],
                               records={1: ('APPROVED', -5.0), 2: ('NOT_PROCESSED', 399.0)}, minimum=1)
        self.assertEqual((result['with_result'], result['without_result']), (1, 2))
        self.assertEqual(result['ratio'], 1.0)

    def test_unresolved_with_result_is_a_failure(self):
        result = measure.judge(released=0.0, attempts=[(1, None), (2, 5.0)],
                               records={1: ('APPROVED', 0.0), 2: ('APPROVED', 0.0)}, minimum=1)
        self.assertEqual((result['ratio'], result['unresolved']), (0.5, 1))

    def test_sample_rules_differ_by_measurement(self):
        one = dict(released=0.0, attempts=[(1, 1.0)], records={1: ('APPROVED', 0.0)})
        self.assertFalse(measure.judge(**one, minimum=20)['valid'])          # recover
        self.assertTrue(measure.judge(**one, exactly=1)['valid'])            # single
        self.assertFalse(measure.judge(**one, exactly=400)['valid'])         # backlog
        few = measure.judge(**one, minimum=20, count_only_below_minimum=True)  # slow
        self.assertTrue(few['valid'])
        self.assertIsNone(few['ratio'])

    def test_restart_without_leftovers_is_invalid(self):
        self.assertFalse(measure.restart_verdict(leftover=0, unresolved=0)['valid'])
        self.assertTrue(measure.restart_verdict(leftover=3, unresolved=0)['passed'])
        self.assertFalse(measure.restart_verdict(leftover=3, unresolved=1)['passed'])

    def test_cohort_is_what_was_unresolved_at_release(self):
        # (id, 생성, 상태, updated_at). 해제 시각은 100
        rows = [(1, 90.0, 'UNKNOWN', 95.0),      # 아직 미확정
                (2, 90.0, 'SUCCEEDED', 100.0),   # 해제 순간에 확정
                (3, 99.9, 'SUCCEEDED', 101.0),   # 해제 직전에 생김
                (4, 90.0, 'SUCCEEDED', 99.0),    # 해제 전에 이미 확정
                (5, 100.0, 'UNKNOWN', 100.5)]    # 해제 뒤에 생김
        self.assertEqual(measure.cohort(rows, released=100.0), [1, 2, 3])

    def test_no_record_attempts_must_wait_for_the_window(self):
        # (id, 생성, 확정, 상태, 사유). 유효 기한은 300초
        ok = (1, 0.0, 301.0, 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED')
        early = (2, 0.0, 299.0, 'NOT_SENT', 'CONFIRMED_NOT_PROCESSED')
        approved = (3, 0.0, 301.0, 'SUCCEEDED', None)
        self.assertEqual(measure.window_violations([ok, early, approved]), [2, 3])

    def test_exactly_sixty_seconds_is_within(self):
        result = measure.judge(0.0, [(1, 60.0), (2, 60.001)],
                               {1: ('APPROVED', 0.0), 2: ('APPROVED', 0.0)}, minimum=1)
        self.assertEqual(result['within_60'], 1)


class LoadTest(unittest.TestCase):
    def test_dropped_iterations_make_the_run_invalid(self):
        self.assertFalse(measure.load_verdict(dropped=1, responses={'201:PAID': 10}, p95=100.0)['valid'])

    def test_other_responses_fail_the_target(self):
        verdict = measure.load_verdict(dropped=0, responses={'201:PAID': 10, '503:NONE': 1}, p95=100.0)
        self.assertTrue(verdict['valid'])
        self.assertFalse(verdict['passed'])


class ClockTest(unittest.TestCase):
    def test_skew_over_one_second_is_rejected(self):
        with self.assertRaises(SystemExit):
            environment.require_clock_skew(1.2)


class ProxyTest(unittest.TestCase):
    """Proxy.java를 가짜 결제사 앞에 띄운다. java 21이 필요하다."""
    # pass: 상태 코드 410과 본문이 그대로 온다
    # drop: 가짜 결제사에는 요청이 닿고 클라이언트는 제한 시간까지 아무것도 받지 못한다. pass로 바꾸면 새 요청은 답을 받는다
    # slow: 같은 keep-alive 연결로 200건을 보내 늦은 비율이 0.1~0.3이다(/__stats로 확인)
```

- [ ] **Step 2: 실패를 확인한다.** `cd bench/payment && python3 -m unittest -v` → import 오류로 FAIL.

- [ ] **Step 3: 도구를 만든다.** 위의 표대로. 정할 것이 남는 곳은 이렇게 한다.
  - **대상 고정:** 먼저 풀고, 푼 시각을 기준으로 나중에 고른다. 먼저 고르면 고른 뒤 풀리기 전에 들어온 거래가 빠진다. 대상은 A의 `AUTHORIZE` 시도 중 `created_at < 해제 시각`이고, 아직 `SENDING`·`UNKNOWN`이거나 `updated_at >= 해제 시각`인 것이다(`measure.cohort`). `created_at`은 TX1이 커밋되기 전에 정해지므로 풀자마자 조회하면 커밋 중인 시도를 놓친다. **해제 5초 뒤에** 고르고, 그때 `information_schema.innodb_trx`에 해제 전에 시작한 트랜잭션이 남아 있으면 끝날 때까지 기다린다. 조건이 시각뿐이라 늦게 골라도 답이 같다. 판정을 고정할 때 같은 조건으로 다시 골라 ID 집합이 다르면 그 측정은 무효다. `lost`의 해제 시각은 프록시가 답한 전환 시각이다. `paused`는 `docker compose pause/unpause mock-a`이고, 실제로 풀리는 순간을 알 수 없으므로 명령을 부르기 **직전** 시각을 쓴다. 복구 시간이 실제보다 길게 나오는 쪽이다. 명령이 걸린 시간도 결과에 남긴다. `finally`에서 반드시 푼다.
  - **확정 시각:** 1초마다 남은 대상을 조회해 `SENDING`·`UNKNOWN`이 아니게 된 시도의 `updated_at`을 읽는다. 앱이 호스트 시계로 적는 값이다. Mock 기록의 시각은 `mock_authorization.created_at`이다.
  - **판정과 검산의 순서:** 대상이 모두 확정되거나 해제 뒤 10분 → 판정 고정 → k6에 SIGINT → 모든 시도와 `PENDING` 작업이 끝날 때까지 최대 10분 → 검산. 판정에 쓴 표본 규칙은 설계 6.1의 표대로이며 결과에 함께 적는다.
  - **`slow`:** 60초에 새 요청을 끊고 이미 보낸 요청의 응답을 모두 받는다. 202는 비최종 상태 전부에 쓰이므로, 본문의 `status`가 `UNKNOWN`인 응답의 `paymentId`만 k6의 출력으로 모아 그 결제의 A `AUTHORIZE` 시도를 대상으로 삼는다. 시작 시각은 기록 시각이고, 부하를 끊은 때부터 10분이 상한이다. 20건보다 적으면 비율을 내지 않는다. 회로 전이는 앱 로그의 `회로 상태 전이`에서 시각과 함께 모은다. 모든 측정 명령이 회로 전이를 남긴다.
  - **`restart`:** 대상은 죽인 직후 DB의 `SENDING`이고 시작 시각은 상태 점검이 다시 200이 된 때다. 0건이면 무효다.
  - **기록 없는 거래:** Mock 기록이 없거나 `NOT_PROCESSED`인 대상은 건수와 함께 생성부터 확정까지의 시간을 따로 남긴다. 하나하나 최종 상태가 `NOT_SENT`, 사유가 `CONFIRMED_NOT_PROCESSED`이고 확정이 생성 뒤 5분보다 이르지 않은지 본다(`measure.window_violations`). 어긋나면 그 측정은 실패다.
  - **`backlog`:** 앱이 떠서 스키마를 만든 뒤 끄고 넣는다. 결제·Leg·시도는 `UNKNOWN`(`WINDOWED`), Mock A에는 같은 요청 ID의 `APPROVED`, 작업은 `PENDING`, `last_outcome='NO_RESPONSE'`, `retry_count=3`, `next_run_at`은 앞으로 1~5분에 고르게, `updated_at`은 1분 전이다. 시도의 `ext_tx_id`는 비운다. 두 구간을 나눠 잰다. 앱이 준비된 때부터 앞당긴 로그까지, 앞당긴 로그부터 400건이 모두 확정될 때까지다. 30초 기준은 뒤의 구간에 쓴다.
  - **검산(`audit.py`):** 설계 6.1의 네 줄을 SQL로 한다. 앱의 `payment_entry`(`AUTHORIZE`)와 두 Mock DB의 `APPROVED`를 요청 ID로 맞춰 결제사, 외부 거래 ID, 금액이 다른 것과 한쪽에만 있는 것의 건수가 모두 0이어야 한다. 하나라도 아니면 그 행의 ID를 보이고 종료 코드 1이다.
  - **알림:** 끝에 `query_range`로 `ALERTS`의 상태별 구간과, 설계 5.8의 알림 여섯 개를 이루는 **비교 하나하나**의 왼쪽 값을 15초 간격으로 읽어 최댓값을 남긴다. `CircuitOpened`는 전이 횟수와 지금 상태 둘, `AuthorizationFailureRatioHigh`는 비율과 호출 수 둘이다. 비율은 호출 수가 20건 이상이던 때의 최댓값을 따로 낸다. 왼쪽 식은 규칙 파일에서 옮기되, 규칙 파일에 그 식이 그대로 있는지 단위 테스트로 확인한다(줄바꿈과 공백은 무시).
  - 적체는 1초마다 `PENDING`이고 실행 시각이 지난 작업의 수와 가장 오래된 것의 나이를 재고 최댓값을 남긴다.
  - 디스크 여유 10GB 미만이면 시작하지 않는다(5c 도구와 같은 기준).

- [ ] **Step 4: 단위 테스트의 통과를 확인한다.** 같은 명령 → PASS. `cd bench/settlement && python3 -m unittest`도 그대로 PASS.

- [ ] **Step 5: 개선 전 jar를 만든다.** 결과는 저장소에 넣지 않는다.

```bash
git worktree add <scratchpad>/base-5d b68e249
(cd <scratchpad>/base-5d && ./gradlew --offline bootJar)
mkdir -p bench/payment/work && cp <scratchpad>/base-5d/build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/payment/work/base.jar
git worktree remove --force <scratchpad>/base-5d
```

- [ ] **Step 6: 짧게 모두 돌려 본다.** `base.jar`로 `load --rps 10 --seconds 10`, `recover --fault lost --seconds 10`, `recover --fault paused --seconds 10`, `single --seconds 10`, `restart`, `slow`. `backlog`는 개선 전 jar가 `NO_RESPONSE`를 읽지 못하므로 Task 4에서 처음 돌린다. 각 결과에 판정과 검산이 있어야 한다. `lost`에서 대상의 Mock 기록이 모두 `APPROVED`인지, `slow`에서 늦춘 비율이 20% 안팎인지 본다. 표본이 20건보다 적어 무효로 나오는 것은 이 단계에서는 정상이다.

- [ ] **Step 7: 검산이 잡아내는지 확인한다.** 검산을 통과한 DB에서 Mock의 `APPROVED` 한 건의 금액을 1 바꾸고 `audit`을 돌린다 → 그 행을 보이고 1로 끝난다. 앱의 원장 한 건을 지운 경우도 같다. 끝나면 `down`으로 비운다.

- [ ] **Step 8: README를 쓴다.** 실행법, 명령별 걸리는 시간, 만들고 지우는 것, 프록시가 하는 일, k6 설치가 필요하다는 것.

- [ ] **Step 9: 커밋.** `결제 부하와 복구 시간을 재는 도구를 더한다`

C-1(개선 전 jar로 `recover --fault lost`를 30·120·300초, 각 1회, 라벨 `base-lost-{초}`)은 커밋 뒤에 **컨트롤러가** 돌린다. 25분쯤 걸린다. 5분 장애의 비율이 4.0처럼 낮게 나오는지 확인하고, 아니면 Task 2로 가지 않고 이유를 찾는다.

---

### Task 2: 조회 실패의 구분과 답이 온 뒤의 간격

설계 5.2의 앞부분, 5.5. U-8과 U-5의 저장 부분.

**Files:**
- Create: `gateway/port/InquiryFailure.java`
- Modify: `gateway/port/InquiryResult.java`, `gateway/port/CancellationInquiryResult.java`, `gateway/adapter/HttpPaymentGateway.java`, `recovery/domain/RecoveryOutcome.java`, `recovery/domain/RecoveryTask.java`, `recovery/application/RecoveryApplier.java`, `recovery/application/CancellationRecoveryApplier.java`
- Test: `gateway/adapter/HttpPaymentGatewayTest.java`, `recovery/domain/RecoveryTaskTest.java`, `recovery/application/InquiryFailureRecoveryTest.java`(새, `RecoveryScenarios` 상속), `ops/api/OpsRecoveryTaskApiTest.java`

**Interfaces:**
- Produces:

```java
/** 조회가 실패한 종류. */
public enum InquiryFailure {
    /** 결제사가 답하지 못했다: 응답 타임아웃, 통신 오류, HTTP 5xx. */
    NO_RESPONSE,
    /** 답은 왔지만 믿을 수 없다. */
    UNTRUSTED
}

// InquiryResult, CancellationInquiryResult 둘 다
record Failed(String reason, InquiryFailure kind) {
    public Failed(String reason) { this(reason, InquiryFailure.UNTRUSTED); }
}

// RecoveryOutcome에 NO_RESPONSE 추가
// RecoveryTask
/** 이번 결과를 반영할 때 이어서 셀 재시도 횟수. 응답 없음 뒤에 처음으로 NOT_FOUND·PENDING이 오면 0이다. */
public int retriesBefore(RecoveryOutcome outcome)
```

`reschedule(outcome, nextRunAt, now)`은 `retryCount = retriesBefore(outcome) + 1`로 바꾸고, 두 Applier의 재예약은 `backoff.nextDelay(task.retriesBefore(outcome) + 1)`을 쓴다.

- [ ] **Step 1: 실패하는 테스트를 쓴다.**

```java
// HttpPaymentGatewayTest: 조회와 취소 조회 둘 다
// 500, 502, 503, 본문이 상한을 넘는 503 -> kind NO_RESPONSE, 사유는 지금과 같다
// 응답 타임아웃, 연결 거부, 본문 정지 -> NO_RESPONSE
// 202, 400, 404, 409, 410, 302, 깨진 본문 -> UNTRUSTED
@ParameterizedTest @ValueSource(ints = {500, 502, 503})
void serverErrorMeansNoResponse(int status)
@ParameterizedTest @ValueSource(ints = {202, 302, 400, 404, 409, 410})
void otherStatusIsUntrusted(int status)

// RecoveryTaskTest
void answerAfterNoResponseRestartsRetryCount()
//   NO_RESPONSE 세 번(retryCount 3) -> reschedule(NOT_FOUND) -> retryCount 1. PENDING도 같다
void amountMismatchAfterNoResponseKeepsCounting()      // 4. CANCEL_CONFLICT, INQUIRY_FAILED도 같다
void notFoundWithoutOutageKeepsCounting()              // NOT_FOUND 세 번 -> 3

// InquiryFailureRecoveryTest (stubInquiry 사용)
void noResponseIsStoredSeparately()                    // last_outcome NO_RESPONSE, 재예약 간격은 지금과 같다
void untrustedAnswerStaysInquiryFailed()
void firstAnswerAfterOutageIsRecheckedIn15Seconds()
//   NO_RESPONSE 세 번 뒤 NOT_FOUND -> next_run_at = now + 15초, retry_count 1, attempt.next_check_at도 같은 시각
void cancellationInquiryFollowsTheSameRules()          // 취소 조회로 위 셋을 확인

// OpsRecoveryTaskApiTest
void noResponseTasksAreListedAndRetried()              // outcome=NO_RESPONSE 필터 200과 한 건, retry 200, next_run_at = now
```

- [ ] **Step 2: 실패를 확인한다.** `--tests '*HttpPaymentGatewayTest' --tests '*RecoveryTaskTest' --tests '*InquiryFailureRecoveryTest' --tests '*OpsRecoveryTaskApiTest'` → 컴파일 오류로 FAIL.

- [ ] **Step 3: 구현한다.** 5xx는 `raw.statusCode()`로 판단하므로 본문 상한 초과 같은 다른 사유보다 먼저 종류를 정한다. 사유 문자열과 우선순위는 그대로다. `RestClientException`을 잡는 두 조회의 `catch`는 모두 `NO_RESPONSE`다. 어댑터 밖에서 `Failed`를 새로 만드는 앱 코드는 없다.

- [ ] **Step 4: 통과를 확인한다.** 같은 필터와 `--tests 'com.paymentlab.recovery.*' --tests 'com.paymentlab.gateway.*'` → PASS. 이어서 전체 테스트. 결제사가 5xx를 답하는 기존 복구 테스트가 `INQUIRY_FAILED`를 기대하면 멈추고 보고한다.

- [ ] **Step 5: 커밋.** `조회 실패를 응답 없음과 믿을 수 없는 답으로 나눈다`

---

### Task 3: 결제사별 선점과 정찰

설계 5.1(스레드 제외), 5.2의 상태, 5.3, 5.7. U-2, U-7c, U-8a. 이 Task가 끝나도 운영 스케줄러는 지금의 `runOnce(owner)`를 쓴다.

**Files:**
- Create: `recovery/application/ProviderSignal.java`, `recovery/application/ProviderHealth.java`
- Modify: `recovery/application/RecoveryHandler.java`, `AuthorizationInquiryHandler.java`, `CancellationInquiryHandler.java`, `CompensationCancelHandler.java`, `RecoveryClaimer.java`, `RecoveryWorker.java`, `ClaimedTask.java`, `ClaimMetrics.java`, `RecoveryProperties.java`, `RecoveryApplier.java`, `CancellationRecoveryApplier.java`, `recovery/domain/RecoveryTask.java`, `recovery/infrastructure/RecoveryTaskRepository.java`, `gateway/adapter/ProviderReferenceGuard.java`, `src/main/resources/application.yml`
- Test: `recovery/application/ProviderHealthTest.java`, `recovery/application/ProviderRecoveryTest.java`(새, `RecoveryScenarios` 상속), `ClaimMetricsTest.java`, `RecoveryTaskTest.java`, `RecoveryPropertiesTest.java`, `gateway/adapter/ProviderReferenceGuardTest.java`

**Interfaces:**
- Consumes: Task 2의 `InquiryFailure`, `RecoveryOutcome.NO_RESPONSE`
- Produces:

```java
/** 조회나 전송 한 번이 결제사의 상태에 대해 알려 주는 것(설계 5.2의 표). */
public enum ProviderSignal {
    ANSWERED, NO_RESPONSE,
    /** 불렀지만 상태를 말해 주지 않는다. 호출 시각만 남긴다. */
    UNCLEAR,
    /** 결제사를 부르지 않았다. 호출 시각도 남기지 않는다. */
    NOT_CALLED
}

// RecoveryHandler<R>에 추가
ProviderSignal signal(R result);
// 승인·취소 조회: Failed(NO_RESPONSE) -> NO_RESPONSE, Failed(UNTRUSTED) -> UNCLEAR, 그 밖은 ANSWERED
// 보상 취소: Sent(Canceled|Rejected) -> ANSWERED, Sent(Unknown) -> UNCLEAR, Skipped -> NOT_CALLED

/** 결제사 하나의 상태. 회로 이벤트가 다른 스레드에서 오므로 모든 메서드는 synchronized다. 처음은 의심이다. */
public class ProviderHealth {
    public ProviderHealth(Duration interval)
    public void called(ProviderSignal signal, Instant now)   // NOT_CALLED면 아무것도 바꾸지 않는다
    public void circuitClosed(Instant now)
    public boolean suspect()
    public boolean probeDue(Instant now)       // 의심이고, 호출한 적이 없거나 마지막 호출 + interval <= now
    public boolean pullCheckDue(Instant now)   // 살아남이고, 확인한 적이 없거나 마지막 확인 + interval <= now
    public Instant aliveAt()                   // 마지막으로 살아남을 확인한 시각. 없으면 null
    /**
     * 당기기 확인이 끝났다. usedAliveAt은 확인을 시작할 때 읽은 aliveAt이다.
     * 그 사이 새 회복 신호가 없었고 newerFailure면 의심으로 바꾼다. 새 신호가 있었으면 의심으로 바꾸지 않고,
     * 당긴 것도 없었으면 확인한 것으로 치지 않아 다음 바퀴에 새 시각으로 다시 확인한다.
     */
    public void pullFinished(Instant usedAliveAt, int pulled, boolean newerFailure, Instant now)
}

// RecoveryClaimer
public Optional<ClaimedTask> claimNext(String owner, String provider, Set<Long> excludedTaskIds)
public Optional<ClaimedTask> claimProbe(String owner, String provider)
// ClaimedTask에 boolean probe 추가. 지금의 11개 인자 생성자는 probe=false로 남긴다

// RecoveryWorker. 기존 runOnce(owner)는 결제사를 가리지 않는 실행으로 남는다(정찰하지 않는다)
@Transactional(propagation = Propagation.NEVER)
public RunReport runOnce(String owner, String provider, ProviderHealth health)
/** claimed는 정찰을 포함해 선점한 수, claimFailed는 선점이 예외로 끝났는지다. */
public record RunReport(int claimed, boolean claimFailed) {}

// RecoveryTask
public void claimForProbe(String owner, Instant leaseUntil, Instant now)  // 유형이 INQUIRE_AUTHORIZATION·INQUIRE_CANCELLATION, PENDING, last_outcome NO_RESPONSE, 유효한 lease 없음, 반영 실패 0. 아니면 예외
public void releaseProbe(Instant now)                                    // lease를 비우고 updatedAt만 now로

// ClaimMetrics
public ClaimMetrics(MeterRegistry registry, ProviderCircuits circuits)
public void failed(String provider)
public void succeeded(String provider)
// 기존 runOnce(owner)는 라벨 값 "ALL"을 쓴다. 설정된 결제사의 시계열은 기동할 때 0으로 만든다

// RecoveryProperties 끝에 @DefaultValue("30s") Duration probeInterval
```

- [ ] **Step 1: 실패하는 테스트를 쓴다.** `ProviderRecoveryTest`는 결제사 B의 작업을 `routePolicies`로 B를 첫 순위에 두어 만든다.

```java
// ProviderHealthTest (Spring 없음)
void startsSuspectAndProbesImmediately()
void noResponseThenAnswerTurnsAlive()
void unclearChangesNothingButCountsAsCall()            // 상태 그대로, probeDue는 interval 뒤
void notCalledChangesNothingAtAll()                    // probeDue가 true면 그대로 true
void probeWaitsForIntervalSinceLastCall()              // 29.999초 false, 30초 true
void pullCheckIsImmediateThenEveryInterval()
void circuitClosedTurnsAliveWithoutCall()
void newerFailureTurnsSuspect()
void recoverySignalDuringPullIsNotOverwritten()
//   aliveAt t0 -> circuitClosed(t2) -> pullFinished(t0, 0, true, t3) -> suspect() false, pullCheckDue(t3) true
//   같은 순서에서 pulled가 1이면 suspect() false, pullCheckDue는 interval 뒤

// ProviderRecoveryTest
void claimsOnlyItsOwnProvider()
//   A, B에 실행할 작업이 하나씩. runOnce(owner, "A", h) -> A만 확정, B 작업 행은 그대로
void lockedCandidatesDoNotHideLaterTasks()
//   A의 작업 121건 중 앞의 120건을 다른 트랜잭션이 FOR UPDATE로 쥔 상태 -> 121번째를 선점한다(후보 한 쪽 50건을 두 번 넘긴다)
void claimDoesNotLockOtherRows()
//   선점 트랜잭션 안(claimer.claimNext 직후)에서 다른 연결이 B의 작업 행과 A의 시도 행을 FOR UPDATE NOWAIT로 잠글 수 있다
void probesOneOverdueOutageTaskWhenSuspect()
//   A의 작업 셋이 NO_RESPONSE, next_run_at이 100·200·300초 뒤 -> 조회 1회, 100초 뒤인 것
void failedProbeLeavesScheduleUntouched()
//   retry_count, next_run_at, last_outcome, attempt.next_check_at이 같다. lease는 비고 updated_at은 now다
void answeredProbeIsAppliedNormally()                  // APPROVED -> PAID, 원장 1건, 작업 DONE
void untrustedProbeAnswerIsRescheduledNormally()       // INQUIRY_FAILED, retry_count + 1, 다음 정찰은 다른 작업
void doesNotProbeWhenDueTaskExistsOrIntervalNotPassedOrAlive()
void doesNotProbeOtherTasks()
//   last_outcome이 null·NOT_FOUND·INQUIRY_FAILED·AMOUNT_MISMATCH, 반영 실패 1, 유효한 lease, PARKED, B의 작업,
//   SEND_COMPENSATION_CANCEL(last_outcome을 SQL로 NO_RESPONSE로 바꾼 것) -> 조회 0회, gateway.cancel 0회
void nothingOverdueMeansNoCallAndNoLog(CapturedOutput output)
void probeRecordsThirtyMinuteAlertOnce(CapturedOutput output)
void skippedCompensationSendDoesNotDelayProbe()
//   보상 취소 전송이 검사에서 걸려 Skipped, 정찰할 때가 된 상태 -> 다음 실행에서 바로 정찰한다

// ClaimMetricsTest
void probeClaimFailuresAccumulate()
//   claimProbe만 예외. runOnce(owner, "A", h) 세 번 -> 연속 실패 1, 2, 3. 정상으로 돌리면 0
void providersAreCountedApart()                        // A 실패 2회, B 성공 -> A는 2, B는 0

// RecoveryPropertiesTest
void probeIntervalMustBePositive()                     // 0, -1초 -> IllegalArgumentException, "probe-interval"

// ProviderReferenceGuardTest
void startupFailsWhenPendingTaskProviderIsNotConfigured()   // 시도는 SUCCEEDED, 작업은 PENDING, 결제사 GONE
void startupFailsWhenProviderDiffersOnlyInCase()            // 설정 A, 시도 a
void parkedAndDoneTasksDoNotBlockStartup()
```

- [ ] **Step 2: 실패를 확인한다.** `--tests '*ProviderHealthTest' --tests '*ProviderRecoveryTest' --tests '*ClaimMetricsTest' --tests '*RecoveryPropertiesTest' --tests '*ProviderReferenceGuardTest'` → 컴파일 오류로 FAIL.

- [ ] **Step 3: 구현한다.**
  - **선점:** 후보 ID를 잠금 없이 `next_run_at, id` 순으로 읽고(조인, 한 쪽에 50건), 제외 목록을 뺀 뒤 순서대로 그 행 하나를 `WHERE id = :id AND <선점 조건> FOR UPDATE SKIP LOCKED`로 잡는다. 한 쪽을 모두 놓치면 마지막 `(next_run_at, id)` 뒤의 다음 쪽을 읽고, 후보가 더 없을 때만 빈 결과다. 정찰도 같은 두 단계이고 조건만 설계 5.3의 대상이다. **작업 유형 조건을 후보 조회, 행을 잠글 때의 재확인, 도메인 메서드에 모두 둔다.** 보상 취소 전송을 정찰하면 취소가 실제로 다시 나간다. 기존 `claimNextDue` 두 개는 남긴다.
  - **실행 순서:** 실행할 작업을 `max-tasks-per-run`까지 처리한다. 하나도 없었고 `probeDue`면 정찰 한 건을 선점해 처리한다. 정찰이 필요한 실행에서는 정찰 선점이 예외 없이 끝난 뒤에만 `succeeded`를 부른다(빈 결과도 성공이다). 필요 없으면 지금처럼 빈 결과에서 부른다.
  - 호출이 끝나면 반영보다 먼저 `health.called(handler.signal(result), clock.instant())`를 부른다. 조회가 예외로 끝나면 불렀는지 알 수 없으므로 `UNCLEAR`다. 정찰할 작업이 없으면 `called`를 부르지 않는다.
  - 정찰이고 결과가 `NO_RESPONSE`면 두 Applier는 검사를 통과한 뒤 `task.releaseProbe(now)`만 한다. `applier.unresolved`와 `cancelUnresolved`를 부르지 않는다.
  - 기동 점검은 `SENDING`·`UNKNOWN` 시도와 `PENDING` 작업의 시도를 합쳐 결제사를 `COLLATE utf8mb4_0900_bin`으로 묶는다. PAID 점검은 그대로다.
  - `application.yml`에 `payment.recovery.probe-interval: 30s`와 설명을 더한다.

- [ ] **Step 4: 통과를 확인한다.** 같은 필터와 `--tests 'com.paymentlab.recovery.*' --tests '*MonitoringNamesTest' --tests '*AlertRulesTest'` → PASS. 이어서 전체 테스트.

- [ ] **Step 5: 커밋.** `복구 작업을 결제사별로 선점하고 의심스러우면 한 건만 정찰한다`

---

### Task 4: 앞당기기와 결제사별 루프

설계 5.1의 스레드, 5.4, 5.6. U-1, U-3, U-4, U-5, U-6, U-7, U-7a, U-7b.

**Files:**
- Create: `recovery/application/RecoveryPuller.java`, `recovery/worker/RecoveryLoop.java`
- Modify: `recovery/domain/RecoveryTask.java`, `recovery/infrastructure/RecoveryTaskRepository.java`, `recovery/worker/RecoveryScheduler.java`, `recovery/worker/RecoverySchedulingConfig.java`, `src/main/resources/application.yml`(스케줄러 풀의 주석)
- Test: `recovery/application/RecoveryPullerTest.java`, `recovery/worker/RecoveryLoopTest.java`(새, 둘 다 `RecoveryScenarios` 상속), `recovery/worker/RecoverySchedulerTest.java`

**Interfaces:**
- Consumes: Task 3의 `ProviderHealth`, `RecoveryWorker.runOnce(owner, provider, health)`, `RunReport`
- Produces:

```java
@Component
public class RecoveryPuller {
    /**
     * aliveAt보다 먼저 실패한 작업을 당긴다. 묶음 하나가 실패하면 로그를 남기고 거기서 멈추며, 예외를 던지지 않는다.
     * pulled는 커밋된 것만 센다. newerFailure는 aliveAt과 같거나 나중에 실패한 대상이 남아 있는지, failed는 도중에 멈췄는지다.
     */
    public PullResult pull(String provider, Instant aliveAt)
    public record PullResult(int pulled, boolean newerFailure, boolean failed) {}
}

// RecoveryTask: 조회 유형 둘 중 하나, PENDING, NO_RESPONSE, 유효한 lease 없음, 반영 실패 0, nextRunAt이 미래, updatedAt < aliveAt이 아니면 예외
public void bringForward(Instant aliveAt, Instant now)   // nextRunAt = now, updatedAt = now. 횟수와 직전 결과는 그대로

/** 결제사 하나의 복구 루프. 스레드를 모른다. */
public class RecoveryLoop {
    public RecoveryLoop(String provider, RecoveryWorker worker, RecoveryPuller puller, ProviderHealth health,
            int maxTasksPerRun, Clock clock)
    /** 한 바퀴. 쉬지 않고 이어야 하면 true. 예외를 밖으로 내지 않는다. */
    public boolean runOnce()
}
```

- [ ] **Step 1: 실패하는 테스트를 쓴다.** 여러 인스턴스는 같은 DB에 `RecoveryLoop`를 둘 만들어 흉내 낸다. 루프마다 `ProviderHealth`가 다르다.

```java
// RecoveryPullerTest
void pullsOnlyOutageTasksOfTheProvider()
//   당겨짐: A, NO_RESPONSE, 미래, 승인 조회와 취소 조회 -> next_run_at = now, version + 1,
//           retry_count·last_outcome·attempt.next_check_at은 그대로
//   그대로(행 전체 비교): NOT_FOUND, PENDING, INQUIRY_FAILED, AMOUNT_MISMATCH, CANCEL_CONFLICT, last_outcome null,
//           반영 실패 1, 유효한 lease, PARKED, DONE, SEND_COMPENSATION_CANCEL(last_outcome을 SQL로 NO_RESPONSE로 바꾼 것), B의 작업, 이미 실행할 시각이 된 작업
void sameOrLaterFailureIsNotPulled()
//   updated_at이 aliveAt - 1마이크로초 / aliveAt / aliveAt + 1초 -> 첫째만 당기고 newerFailure = true
void expiredLeaseIsPulled()
void lockedRowIsSkippedWithoutWaiting()
//   다른 트랜잭션이 작업 행을 쥔 채 pull -> 바로 돌아오고 pulled에서 빠진다. 그 트랜잭션이 롤백된 뒤 다시 pull -> 당겨진다
void pullNeverLocksAttempts()
//   다른 트랜잭션이 시도 행을 쥔 채 pull -> 바로 끝나고 당겨진다
void failureInSecondBatchKeepsFirstAndReportsIt()
//   대상 150건, 두 번째 묶음에서 예외 -> pulled 100, failed true, 앞의 100건만 당겨져 있다. ERROR 로그는 예외 클래스 이름만
void staleClaimAfterPullIsDiscarded()
//   lease가 만료된 선점의 결과를 pull 뒤에 반영 -> 버려진다(VERSION_CHANGED)

// RecoveryLoopTest
void outageThenAnswerPullsTheRest()
//   A의 작업 셋이 NO_RESPONSE로 5분 뒤 예약. 30초 뒤 정찰이 APPROVED -> 이어진 바퀴에서 나머지도 확정. 시계는 1초 넘게 가지 않는다
void singleTaskIsConfirmedByProbe()                    // R-3의 축소판
void circuitClosingPullsWithoutInquiry()
//   providerCircuits의 A 회로를 OPEN -> HALF_OPEN -> CLOSED. 다음 바퀴에서 조회 전에 당겨진다. B 회로가 닫히면 A는 그대로
void poisonTaskIsNeitherPulledNorProbed()
//   한 거래만 늘 UNTRUSTED, 다른 거래는 성공 / 장애 뒤 회복 / 새 RecoveryLoop(재시작) -> 그 거래의 간격이 15초, 1분, 5분, 5분
void alternatingSignalsPullAtMostOncePerInterval()
//   조회가 NO_RESPONSE와 APPROVED를 1초마다 번갈아 120초. puller를 스파이로 두어 pull이 불린 시각을 모은다
//   -> 이웃한 두 호출의 간격이 모두 30초 이상이다. 당길 것이 없는 경우로도 한 번 더 돌린다
void idleInstanceDoesNotPullDuringOutage()
//   루프 X는 살아남(aliveAt = t0), 루프 Y가 t0+10초에 NO_RESPONSE. X를 30초마다 5분 돌린다
//   -> X는 다른 작업의 next_run_at을 바꾸지 않고 30초마다 최대 한 건만 조회한다
void partlyFailedPullStillCountsTowardInterval()
//   pull이 (100, false, true)를 돌려주면 다음 확인은 30초 뒤, (0, false, true)면 다음 바퀴
void circuitClosingDuringPullIsKept()
//   pull이 끝나기 직전에 래치로 멈추고 A 회로를 닫은 뒤 푼다. newerFailure였어도 의심이 되지 않고 다음 바퀴에 당겨진다
void answerBetweenProbeClaimAndTimeoutDoesNotPull()
//   Y가 정찰을 선점(t0) -> X가 답을 받음(t0+1) -> Y가 NO_RESPONSE로 놓음(t0+2) -> X의 다음 확인은 당기지 않고 의심이 된다
void crashedProberTaskIsRecovered()
//   Y가 정찰을 선점하고 반영하지 않음. X는 살아남. lease 만료 뒤 X의 바퀴들로 확정되고, Y의 늦은 반영은 버려진다
void fullRunContinuesOnlyWhenAlive()
//   실행할 작업 11건, 답이 오면 runOnce() = true / 모두 NO_RESPONSE면 false / 3건뿐이면 false
void unexpectedErrorKeepsLoopAlive(CapturedOutput output)
//   puller나 worker가 RuntimeException -> runOnce()는 false, ERROR 한 줄(예외 클래스 이름만), 다음 바퀴는 정상
void pullIsLoggedOnceWithProviderAndCount(CapturedOutput output)

// RecoverySchedulerTest (스케줄러를 켠 컨텍스트)
void blockedProviderDoesNotBlockTheOther()
//   A의 조회를 래치로 멈춘 채 B의 작업이 PAID가 된다. 그 뒤 래치를 푼다
void closingTheContextStopsContinuousRuns()
//   이어 달리기 중(작업이 계속 생기도록 stub) close() -> 5초 안에 끝나고 recovery- 스레드가 남지 않는다
```

- [ ] **Step 2: 실패를 확인한다.** `--tests '*RecoveryPullerTest' --tests '*RecoveryLoopTest' --tests '*RecoverySchedulerTest'` → 컴파일 오류로 FAIL.

- [ ] **Step 3: 구현한다.**
  - **`pull`:** 대상의 ID와 `updated_at`을 잠금 없이 읽는다. `aliveAt`보다 이른 것만 100건씩 한 트랜잭션(`READ_COMMITTED`)으로, 행마다 `WHERE id = :id AND <대상 조건> AND updated_at < :aliveAt FOR UPDATE SKIP LOCKED`로 잡아 `bringForward`한다. `IN` 목록으로 잠그지 않는다. 작은 테이블에서 요청하지 않은 행까지 잠그는 것을 5c에서 확인했다. 당긴 것이 있으면 커밋한 뒤 INFO `밀린 복구 조회를 앞당겼습니다: provider={}, count={}`를 남긴다.
  - **한 바퀴:** (1) `pullCheckDue`면 당기기 확인, (2) `worker.runOnce(...)`, (3) `pullCheckDue`면 다시 확인. (2)에서 살아난 것을 알면 (3)이 바로 당긴다. 확인은 `aliveAt`을 한 번 읽어 `pull`에 넘기고, 같은 값을 `pullFinished`에 돌려주는 것이다. 도중에 멈췄고(`failed`) 커밋된 것이 하나도 없을 때만 `pullFinished`를 부르지 않아 다음 바퀴에 다시 한다. 그때는 같은 바퀴의 (3)을 건너뛴다. DB가 고장 난 동안 한 바퀴에 두 번 시도하지 않는다. 일부라도 커밋됐으면 당긴 것으로 기록하고 나머지는 30초 뒤에 확인한다.
  - **이어 달리기:** `true`인 조건은 선점 예외가 없고, 의심이 아니고, `claimed == maxTasksPerRun`이거나 (3)에서 당긴 것이 있는 것이다.
  - **`RecoveryScheduler`:** `ProviderCircuits.providers()`마다 루프, UUID 소유자, 스레드(`recovery-<결제사>`) 하나를 둔다. `poll-interval`의 고정 간격으로 돌리고, `runOnce()`가 `true`인 동안은 쉬지 않고 잇되 닫히는 중이면 멈춘다. 앱이 요청을 받을 준비가 된 뒤에 시작하고, 닫힐 때 스레드를 중단시킨 뒤 최대 5초 기다린다. `@Scheduled`는 지운다.
  - **회로:** 스케줄러가 결제사마다 회로의 상태 전이를 듣고 `HALF_OPEN → CLOSED`에서 `health.circuitClosed(clock.instant())`만 부른다. 이 연결은 루프를 만드는 한 곳에 두고 `RecoveryLoopTest`도 그것을 쓴다.

- [ ] **Step 4: 통과를 확인한다.** 같은 필터와 `--tests 'com.paymentlab.recovery.*' --tests '*Acceptance*'` → PASS. 이어서 전체 테스트.

- [ ] **Step 5: 실제 앱으로 짧게 확인한다.** `bootJar`로 새 jar를 만들어 `bench/payment/work/new.jar`에 둔다. `recover --fault lost --seconds 120`, `backlog --rows 400`, `single --seconds 60`을 한 번씩 돌린다. 1분 내 확정 비율과 검산, 앱 로그의 앞당긴 건수를 보고에 적는다.

- [ ] **Step 6: 커밋.** `결제사마다 복구 루프를 두고 살아나면 밀린 조회를 앞당긴다`

---

### Task 5: 최종 측정, 알림 수치, 문서

설계 5.8, 6.3, 6.4, 8장, 9장. 측정은 오래 걸리므로 **컨트롤러가 돌리고**, 규칙과 문서는 측정값을 받은 구현자가 쓴다. 측정 전에 전체 브랜치 리뷰를 마친다.

**Files:**
- Create: `docs/performance/phase5d-payment-load-recovery.md`
- Modify: `monitoring/prometheus/rules/payment-lab.rules.yml`, `monitoring/prometheus/tests/payment-lab.test.yml`, `docs/spec/decisions.md`, `README.md`

- [ ] **Step 1: 최종 jar로 잰다.** 전원을 연결하고, 다른 테스트를 돌리지 않는다. 라벨은 `final-<이름>-<회차>`다.

| 순서 | 명령 | 회차 | 어림 시간 |
|---|---|---|---|
| L-1 | `load` 10·50·100 TPS | 3 | 25분 |
| A-1 | `soak` | 1 | 15분 |
| R-1 | `recover --fault lost` 30·120·300초 | 3 | 45분 |
| R-2 | 같은 것에 `--quiet` | 3 | 45분 |
| R-3 | `single --seconds 300` | 3 | 20분 |
| R-4 | `recover --fault paused --seconds 300` | 3 | 50분 |
| R-5, R-6, P-1 | `restart`, `backlog --rows 400`, `slow` | 3 | 20분 |

  실패하거나 무효면 멈추고 이유를 찾는다. 무효인 회차는 버리고 다시 재되, 버린 것과 이유를 적는다. **목표에 못 미친 회차는 버리지 않는다.**

- [ ] **Step 2: 완료 조건과 맞춰 본다.** 설계 6.4의 L-1\~A-1을 하나씩 대조한다. R-1\~R-4는 3회 각각 95% 이상이어야 한다. 못 미치면 원인(정찰까지의 시간, 당긴 시각, 남은 처리 시간)을 앱 로그와 결과에서 나눠 보고 사용자에게 알린다.

- [ ] **Step 3: 알림 수치를 정한다.** `soak`에서 켜진(`firing`) 알림이 있으면 고친다. 대기(`pending`)에만 들어갔으면 이어진 시간과 최댓값을 적고, 지속 조건의 절반을 넘겼을 때만 사용자에게 알려 고칠지 묻는다. R-1의 300초에서 `RecoveryStuck`이 켜졌으면, 임계값을 그 측정의 최댓값보다 크고 가장 가까운 30초의 배수로 올린다. 켜지지 않았으면 그대로 둔다. `CircuitOpened`는 R-1의 모든 회차에서 켜져야 한다. 수치를 바꾸면 규칙 테스트를 먼저 고쳐 실패를 보고, 규칙을 고친다(`--tests '*AlertRulesTest' --tests '*MonitoringNamesTest'`). **고친 규칙으로 `soak` 1회와 R-1의 300초 1회를 다시 재어**, 정상 부하에서 켜지지 않고 장애에서 기대대로 움직이는지 확인한다. 이 두 회차의 복구 비율도 함께 적되, 앞의 3회를 대신하지 않는다. 규칙 파일 첫머리의 "수치는 실측 전의 가정이다"를 실측과 대조한 여섯 개와 규칙에서 나온 나머지로 나눠 적는다.

- [ ] **Step 4: 성능 문서를 쓴다.** 조건, 부하 표(3회와 중앙값), 복구 표(개선 전 1회 대 개선 후 3회), 새 결제가 없을 때, 한 건뿐일 때, 전체 정지와 기록 없는 거래, 강제 종료, 400건 적체, 한쪽만 느린 경우, 알림 대조, 버린 회차, 한계, 다시 재는 법. 개선 후의 값은 모두 실측이다. 계산이나 추정에는 그렇게 적는다.

- [ ] **Step 5: `decisions.md`와 README를 고친다.**
  - `decisions.md`: "Phase 5d 부하·복구 결정" 절(사용자 결정, 설계 4.3, 구현하며 정한 것, 고친 기존 테스트, 한계, 이월, 전체 테스트 결과, 리뷰 기록). 5b에서 5d로 미룬 항목(1209, 1247행 부근)과 "조회 간격", "선점 실패" 절에 결과를 표시한다.
  - README: 5d 한 줄과 링크, `payment.recovery.probe-interval`, "복구 작업 점검"의 결제사별 루프·정찰·앞당기기 로그, 지표의 `provider` 라벨, "알림 대응"의 수치와 가정 문구, `RecoveryStuck`과 `CircuitOpened`가 함께 켜진 경우의 뜻, `NO_RESPONSE`의 배포·롤백 순서. 롤백 SQL은 다음과 같다.

```sql
-- 새 버전 앱을 모두 내린 뒤, 옛 버전을 띄우기 전에 실행한다
UPDATE recovery_task SET last_outcome = 'INQUIRY_FAILED' WHERE last_outcome = 'NO_RESPONSE';
```

- [ ] **Step 6: 전체 테스트를 돌린다.** 두 모듈과 `bench/settlement`, `bench/payment`의 단위 테스트. 실패 0.

- [ ] **Step 7: 문서의 Codex 리뷰를 받고 커밋한다.** `Phase 5d 측정 결과와 알림 수치, 결정 기록`
