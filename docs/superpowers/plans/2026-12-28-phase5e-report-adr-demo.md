# Phase 5e 테스트 리포트·ADR·시연 README 구현 계획

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 이 저장소를 처음 보는 개발자가 README 한 장과 명령 하나로 무엇을 풀었고 무엇이 검증됐는지 알게 한다.

**Architecture:** 지금 README의 운영 절차를 `docs/operations.md`로 그대로 옮기고, 시연 스크립트·테스트 리포트·ADR을 먼저 만든 뒤, 그것들을 가리키는 새 README를 마지막에 쓴다. 앱과 Mock의 동작은 바꾸지 않는다.

**Tech Stack:** Markdown, mermaid, Python 3.9+ 표준 라이브러리, Docker Compose, Java 21(jar 빌드만).

**Spec:** `docs/superpowers/specs/2026-12-28-phase5e-report-adr-demo-design.md`(이하 "설계", 커밋 `cb6ea5f`). 각 Task는 표시한 절을 함께 읽는다.

## Global Constraints

- 자바 파일은 `PointReservationReader`의 주석 한 줄만 고친다. 테스트를 더하거나 고치지 않는다. 맞는 테스트가 없으면 "없음"이라고 적고 보고한다.
- `docs/spec/decisions.md`의 기존 줄, 지난 설계서·계획서·리뷰는 고치지 않는다. `decisions.md`에는 맨 위 안내 한 줄과 끝의 5e 절만 더한다.
- 성능 수치는 `docs/performance/phase5c-settlement-batch.md`와 `phase5d-payment-load-recovery.md`에 있는 것만 쓴다. 수치 곁에 "개발용 노트북의 값이며 운영 성능이 아니다"를 밝히고, 추정값은 추정이라고 적는다. 개선 전 값은 1회 측정임을 적는다.
- 개인 프로젝트의 결과를 실무 성과로 적지 않는다. 특정 회사의 실제 시스템으로 읽히게 쓰지 않는다. 새 문서에 회사 이름과 PDF의 로컬 경로를 적지 않는다. PDF는 "설계 제안서 p.N"이라고 부른다.
- 기록에 없는 이유나 대안을 지어내지 않는다.
- 문서는 한국어, 쉬운 말로 쓴다. 과장하는 말("완벽", "강력한", "혁신")과 이모지를 쓰지 않는다.
- 시연은 compose 프로젝트 `paylab-demo`만 만들고 지운다. 개발용 컨테이너, 볼륨 `payment-lab_mysql-data`, 포트(3306, 8080, 8081, 8091, 8092, 9090, 3000), 다른 프로젝트의 컨테이너를 건드리지 않는다.
- Gradle은 `./gradlew --offline`으로 돌리고 같은 폴더에서 두 실행을 겹치지 않는다(시연 스크립트의 빌드는 `--offline` 없이).
- 커밋 메시지는 한국어, 끝에 `Co-Authored-By`를 붙인다. 푸시하지 않는다.

**링크 검사.** Task 1, 3, 4, 5의 끝에서 저장소 루트에서 돌린다. 출력이 `문제 0`이어야 한다. 저장소에 커밋하지 않는다.

```bash
python3 - <<'PY'
import glob, pathlib, re
bad = []
docs = ['README.md', 'docs/operations.md', 'docs/test-report.md', 'docs/spec/decisions.md', *glob.glob('docs/adr/*.md')]
def slug(h):
    return re.sub(r'[^\w\- ]', '', h.strip().lower()).replace(' ', '-')
def heads(p):
    text = re.sub(r'```.*?```', '', p.read_text(), flags=re.S)
    return [m.group(1) for m in re.finditer(r'^#+ (.+)$', text, re.M)]
for d in filter(lambda x: pathlib.Path(x).exists(), docs):
    text = re.sub(r'```.*?```', '', pathlib.Path(d).read_text(), flags=re.S)
    for target in re.findall(r'\]\(([^)\s]+)\)', text):
        if re.match(r'[a-z]+:', target): continue
        path, _, anchor = target.partition('#')
        p = (pathlib.Path(d).parent / path) if path else pathlib.Path(d)
        if not p.exists(): bad.append((d, target)); continue
        if anchor and anchor not in map(slug, heads(p)): bad.append((d, target))
ops = pathlib.Path('docs/operations.md')
if ops.exists():
    for f in ('monitoring/prometheus/rules/payment-lab.rules.yml', 'monitoring/prometheus/tests/payment-lab.test.yml'):
        for line in pathlib.Path(f).read_text().splitlines():
            m = re.search(r'runbook: \'?(\S+) "(.+)" 절', line)
            if m and (m.group(1) != 'docs/operations.md' or m.group(2) not in heads(ops)): bad.append((f, line.strip()))
print(*bad, sep='\n'); print('문제', len(bad))
PY
```

## Review Focus

설계가 직접 묻지 않지만 겪기 쉬운 것. 확인은 괄호의 Task에 있다.

1. 앞 시연이 강제로 죽어 컨테이너와 볼륨이 남은 채 다시 실행: 지우고 처음부터 성공한다. (Task 2)
2. 시연 도중 Ctrl+C: 컨테이너와 볼륨이 남지 않는다. (Task 2)
3. Docker가 꺼져 있거나 28080을 다른 프로그램이 씀: 스택 추적이 아니라 할 일을 한 줄로 알려 준다. (Task 2)
4. 저장소 루트가 아닌 폴더에서 `python3 demo.py` 실행: 똑같이 동작한다. (Task 2)
5. 알림을 받은 운영자가 `runbook`의 절을 찾음: 그 이름의 절이 `docs/operations.md`에 있다. (Task 1)

---

### Task 1: 운영 절차를 `docs/operations.md`로 옮기기 (설계 4.2)

**Files:**
- Create: `docs/operations.md`
- Modify: `README.md`, `monitoring/prometheus/rules/payment-lab.rules.yml`, `monitoring/prometheus/tests/payment-lab.test.yml`, `src/main/java/com/paymentlab/settlement/infrastructure/PointReservationReader.java:21`, `docs/spec/decisions.md`(맨 위 한 줄)

**Interfaces:**
- Produces: `docs/operations.md`. 절 이름은 옛 README와 글자까지 같다. Task 3~5가 여기로 링크한다.

- [ ] **Step 1: 옮긴다.** `docs/operations.md`는 아래 머리글 뒤에 `git show 3f85ba4:README.md | sed -n '38,$p'`의 출력을 그대로 잇는다. 고치는 것은 상대 링크의 `docs/` 접두뿐이다(`docs/spec/…` → `spec/…`, `docs/performance/…` → `performance/…`).

  ```markdown
  # 운영 안내

  앱을 띄우고, 쓰고, 문제가 생겼을 때 대응하는 절차다. 프로젝트 소개는 [README](../README.md)를 본다.

  ```

- [ ] **Step 2: 대조한다.** `diff <(git show 3f85ba4:README.md | sed -n '38,$p') <(sed -n '5,$p' docs/operations.md)`. 상대 링크가 있는 두 줄만 다르다.
- [ ] **Step 3: README의 38행부터 끝까지를 지우고** "실행과 운영 절차는 [docs/operations.md](docs/operations.md)에 있다." 한 줄을 둔다. 1~37행의 `(아래 "X")`는 `([운영 안내](docs/operations.md)의 "X")`로 바꾼다. README는 Task 5에서 새로 쓴다.
- [ ] **Step 4: 참조를 고친다.** 두 yml의 `runbook` 값 `README "X" 절`을 모두 `docs/operations.md "X" 절`로, 자바 주석의 `README "포인트 이상 예약 대조"`를 `docs/operations.md "포인트 이상 예약 대조"`로 바꾼다. `decisions.md`의 제목 바로 아래에 `> 이 문서의 README "X"는 Phase 5e(2026-12-28)부터 [docs/operations.md](../operations.md)의 "X" 절이다. 설계서와 계획서도 같다.`를 넣는다.
- [ ] **Step 5: 확인한다.** 링크 검사 `문제 0`. `grep -rn 'README "' monitoring src`의 출력이 없다. `./gradlew --offline :test --tests '*AlertRulesTest'` 통과.
- [ ] **Step 6: 커밋한다.** `docs: 운영 절차를 docs/operations.md로 옮김`

### Task 2: 시연 스크립트 (설계 4.5)

**Files:**
- Create: `demo/demo.py`, `demo/compose.yml`, `demo/Dockerfile`

**Interfaces:**
- Produces: `python3 demo/demo.py [--keep]`. 성공 0, 검사 실패나 준비 실패 1, 중단 130. Task 5가 실제 출력을 README에 싣는다.
- `demo.py`의 함수(확인 단계가 이름으로 쓴다): `main(argv=None) -> int`, `check(label, expected, actual)`(다르면 `DemoFailure`), `approvals_of(payment_id) -> int`(두 결제사에서 그 결제의 승인 건수), `total_approvals() -> int`.

- [ ] **Step 1: `demo/compose.yml`과 `demo/Dockerfile`을 쓴다.** `bench/payment/compose.yml`의 mysql, mock-a, mock-b를 본으로 하되 `name: paylab-demo`이고 이 셋에는 `ports`가 없다. `demo/`는 한 단계 얕으므로 Mock의 `build`는 `../mock-gateway`다. 두 Mock에는 HTTP 포트가 열렸는지 보는 healthcheck를 더한다(Mock은 자기 마이그레이션을 끝낸 뒤에 포트를 연다. 이미지에 curl이 있다고 가정하지 않는다): `test: ["CMD", "bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8090"]`, 간격 2초, 재시도 60. 앱 서비스는 다음과 같다.

  ```yaml
    app:
      # 저장소 전체를 빌드에 넘기지 않도록 jar가 있는 폴더만 쓴다
      build: {context: ../build/libs, dockerfile: ../../demo/Dockerfile}
      ports: ["127.0.0.1:28080:8080"]
      environment:
        PAYMENT_ONLINE_TOKEN: "${DEMO_ONLINE_TOKEN:-}"
        # 시연에 쓰지 않는 API는 빈 값으로 고정해 모두 401이 되게 한다
        PAYMENT_POS_TOKEN: ""
        PAYMENT_OPS_TOKEN: ""
        SPRING_DATASOURCE_URL: "jdbc:mysql://mysql:3306/payment_lab?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8"
        SPRING_DATASOURCE_USERNAME: paymentlab
        SPRING_DATASOURCE_PASSWORD: paymentlab
      # 환경 변수로 주면 결제사 이름이 소문자가 되어 기동하지 않는다
      command:
        - --payment.gateway.providers.A.base-url=http://mock-a:8090
        - --payment.gateway.providers.B.base-url=http://mock-b:8090
      # Mock보다 먼저 응답하면 첫 결제가 실패할 수 있어 셋을 모두 기다린다
      depends_on:
        mysql: {condition: service_healthy}
        mock-a: {condition: service_healthy}
        mock-b: {condition: service_healthy}
  ```

  `Dockerfile`은 `eclipse-temurin:21-jre`에 `payment-lab-0.0.1-SNAPSHOT.jar`를 `/app.jar`로 넣고 `ENTRYPOINT ["java", "-jar", "/app.jar"]`로 띄운다. 앱의 시작 조건(라우팅 정책의 시드 등)은 띄워서 확인한다.

- [ ] **Step 2: `demo/demo.py`를 쓴다.** 순서는 다음과 같다. 표준 라이브러리만 쓰고, 경로는 파일 위치를 기준으로 잡는다.
  1. `docker version`이 5초 안에 답하지 않으면 "Docker Desktop을 켠 뒤 다시 실행하세요"로 끝낸다.
  2. 앞에서 남은 것을 `docker compose -p paylab-demo -f demo/compose.yml down -v --rmi local --remove-orphans`로 지운다. 그 뒤에도 28080이 쓰이고 있으면 그 포트를 비우라고 알리고 끝낸다.
  3. 온라인 비밀값을 `secrets.token_hex(16)`으로 만들어 compose 프로세스의 환경 변수 `DEMO_ONLINE_TOKEN`으로만 넘긴다. 출력하지 않는다. 컨테이너를 만들 때 값이 정해지므로 띄우기 전에 만든다.
  4. `./gradlew :bootJar :mock-gateway:bootJar`로 jar를 만들고 `up -d --build`로 띄운다. 실패하면 마지막 20줄을 보여 준다.
  5. 인증 없는 `GET /v1/payments/1`이 401을 줄 때까지 기다린다(최대 120초). 인증 없는 `GET /v1/ops/recovery-tasks`(실제 경로는 `OpsRecoveryTaskController`에서 확인)도 401인지 검사한다.
  6. `orders`에 회원 1의 온라인 주문 `DEMO-1`(30,000원)과 `DEMO-2`(80,000원)를 넣는다. SQL은 `docker compose exec -T mysql mysql`로 돌린다.
  7. 세 장면을 설계 4.5의 표대로 돌린다. 장면 2의 확정은 0.5초 간격으로 최대 60초 기다린다. 장면마다 끝에서 `total_approvals()`(두 결제사 DB 전체의 승인 건수)도 검사한다. 장면 1 뒤 1, 장면 2 뒤 2, 장면 3 뒤 2다.
  8. `finally`에서 2번의 명령으로 지운다. 지우는 명령이 실패하면 그 출력과 직접 지우는 명령을 보여 주고 1로 끝낸다. SIGTERM도 같은 길로 끝낸다. `--keep`이면 남기고, 지우는 명령과 비밀값을 보는 명령(`docker compose -p paylab-demo exec app printenv PAYMENT_ONLINE_TOKEN`)을 알려 준다.

  건수는 다음 SQL로 센다. 시도는 상태와 관계없이 세고, 두 결제사를 함께 본다.

  ```sql
  -- 승인 시도
  SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg g ON g.id = a.leg_id
  WHERE g.payment_id = ? AND a.operation = 'AUTHORIZE';
  -- 승인 원장
  SELECT COUNT(*) FROM payment_entry e JOIN payment_leg g ON g.id = e.leg_id
  WHERE g.payment_id = ? AND e.action = 'AUTHORIZE';
  -- 그 결제의 결제사 승인. 요청 ID는 결제사 안에서만 유일하므로 결제사도 맞춘다
  SELECT COUNT(*) FROM (SELECT 'A' AS provider, request_id FROM mockpg.mock_authorization WHERE status = 'APPROVED'
    UNION ALL SELECT 'B', request_id FROM mockpg_b.mock_authorization WHERE status = 'APPROVED') m
  JOIN payment_attempt a ON m.provider = a.provider COLLATE utf8mb4_0900_bin AND m.request_id = a.merchant_request_id
  JOIN payment_leg g ON g.id = a.leg_id WHERE g.payment_id = ? AND a.operation = 'AUTHORIZE';
  -- 결제사 전체의 승인: 위의 m에서 COUNT(*)
  ```

  앱의 테이블은 `payment_lab`에 있다. 두 DB를 함께 읽으므로 root로 접속한다.

- [ ] **Step 3: 연달아 두 번 돌린다.** 앞뒤로 `docker ps -a --format '{{.Names}}' | sort`와 `docker volume ls -q | sort`를 저장해 견준다. 두 번 모두 0으로 끝나고 목록이 같다. 전체 출력을 보고서에 싣는다.
- [ ] **Step 4: 실패하는 길을 확인한다.** 각각의 종료 코드와 출력을 보고서에 싣는다. `--keep`이 아닌 경우마다 **끝난 직후, 다음 실행 전에** `docker ps -a`와 `docker volume ls`에 `paylab-demo`가 하나도 없는지 확인한다.
  - 검사 실패: `cd demo && python3 -c "import demo,sys; demo.approvals_of=lambda _: 2; sys.exit(demo.main([]))"` → 1, 기대값과 실제 값이 나온다. 저장소 루트가 아닌 곳에서 도는지도 이것으로 확인한다.
  - 앞의 것이 남음: `--keep`으로 끝낸 뒤 다시 실행 → 0.
  - 중단: 장면 1이 시작된 뒤 SIGINT → 130.
  - 포트 사용 중: `python3 -m http.server 28080 --bind 127.0.0.1`을 띄워 두고 실행 → 1, 한 줄 안내. 띄운 서버만 끝낸다.
  - Docker가 꺼짐: Docker Desktop을 끄지 말고 `DOCKER_HOST=unix:///nonexistent.sock`으로 실행 → 1, 한 줄 안내.
- [ ] **Step 5: 커밋한다.** `feat: 응답 유실 복구까지 스스로 검사하는 시연 스크립트`

### Task 2 뒤, Task 3 앞: 전체 테스트 (컨트롤러)

Task 2의 검토가 끝난 커밋에서 한 번 돌린다. 시연과 겹쳐 돌리지 않는다. 약 7분 동안 Mac이 바쁘다.

```bash
# <scratchpad>는 실행하는 세션의 임시 폴더. 저장소 밖이며 커밋하지 않는다
cat > <scratchpad>/heap.init.gradle.kts <<'K'
allprojects { tasks.withType<Test>().configureEach { maxHeapSize = "2g" } }
K
caffeinate -is ./gradlew --offline --parallel -I <scratchpad>/heap.init.gradle.kts :mock-gateway:test --rerun :test --rerun
(cd bench/payment && python3 -m unittest) && (cd bench/settlement && python3 -m unittest)
```

두 모듈의 `build/test-results/test/*.xml`에서 `tests`·`failures`·`errors`·`skipped`를 더해 날짜, 커밋과 함께 Task 3에 넘긴다. 실패가 있으면 Task 3으로 가지 않는다.

### Task 3: 테스트 리포트 (설계 4.3)

**Files:**
- Create: `docs/test-report.md`

**Interfaces:**
- Consumes: 컨트롤러가 Task 1·2 뒤의 커밋에서 돌린 전체 테스트 결과(건수, 날짜, 커밋). 작업 지시에 적어 준다. 이 뒤로는 문서만 바뀌므로 다시 돌리지 않는다.
- Produces: `docs/test-report.md`. Task 5의 결과 표가 링크한다.

- [ ] **Step 1: 대응표의 근거를 읽는다.** 아래는 이름으로 찾은 후보다. **메서드 본문을 읽어 그 조건을 실제로 단언하는 것만** 표에 올리고, 더 맞는 것이 있으면 바꾼다.

  | 항목 | 후보 |
  |---|---|
  | I-01 | `PaymentTest`(65·72행 부근, `legSumOverflowIsAmountMismatch`), `PaymentServiceIntegrationTest`(682행 부근). DB: `chk_payment_leg_amount` |
  | I-02 | `PaymentTest`(355행 부근), `CardLedgerEvidenceTest` |
  | I-03 | `PaymentTest`(408행 부근), `CardLedgerEvidenceTest`, `PointAcceptanceTest.t08bLostCancelResponseRestoresExactlyOnce` |
  | I-04 | `PointInvariants`를 부르는 `PointAcceptanceTest`, `t06ConcurrentPointUseKeepsAvailableNonNegative` |
  | I-05 | `t03_*`, `t04_*`, `t01_*`. DB: `uk_payment_entry_source_ref`, `uk_payment_entry_leg_action`, `uk_payment_attempt_provider_request`, `uk_point_ledger_ref_action` |
  | I-06 | `SettlementAcceptanceTest.t11a_*`, `CloseSettlementJobTest`의 `closedGroupKeepsItsPolicyAfterRetroactiveRegistration`·`staleRunCannotWriteAfterNewRunClosed`. DB: `uk_settlement_item_source_ref` |
  | T01·T02 | `PaymentConcurrencyAcceptanceTest.t01_*`(2개), `t02_*` |
  | T03·T04 | `RecoveryAcceptanceTest.t03_*`, `t04_*`. 프로세스 종료는 5d의 앱 강제 종료 측정 |
  | T05 | `RoutingAcceptanceTest.t05_*`(4개), `RoutingAutoTransitionAcceptanceTest.t05_*` |
  | T06·T07 | `PointAcceptanceTest.t06*`, `t07*` |
  | T08 | `CancelAcceptanceTest.t08aCancelResponseLost`, `PointAcceptanceTest.t08b*` |
  | T09 | `SettlementAcceptanceTest.t09a`\~`t09f` |
  | T10 | `SettlementAcceptanceTest.t10c_*`, `t10e_*`, `CloseSettlementJobTest`의 중단 시험, 5c의 B-6·B-6a |
  | T11 | `SettlementAcceptanceTest.t11a`\~`t11d` |

- [ ] **Step 2: 설계 4.3의 여섯 절로 쓴다.** 200줄 이하. 시나리오 표의 "명세와 다르게 확인한 점"은 설계 제안서 p.18의 Then과 테스트의 단언을 견줘 적는다. 실패에서 고친 것 5개 안팎은 5c·5d 성능 문서와 `decisions.md`에 증상, 원인, 고친 방법, 다시 확인한 방법이 모두 적힌 것만 고르고 근거를 링크한다. 응답 유실 32.1% → 100%와 통계 0행의 실행 계획은 반드시 넣는다.
- [ ] **Step 3: 확인한다.** 표에 적은 테스트 메서드가 모두 있는지 `grep`으로 보고, 성능 수치를 원문과 한 줄씩 맞춰 본다. 링크 검사 `문제 0`. 맞는 테스트가 없던 항목은 보고서에 따로 적는다.
- [ ] **Step 4: 커밋한다.** `docs: 불변식·시나리오와 테스트를 잇는 테스트 리포트`

### Task 4: ADR 10개 (설계 4.4)

**Files:**
- Create: `docs/adr/README.md`와 아래 10개

**Interfaces:**
- Produces: 아래 파일 이름. Task 5가 0001, 0002, 0009와 목록으로 링크한다.

- [ ] **Step 1: 근거를 읽고 쓴다.** 하나에 60줄 이하. 절은 `상태`(채택, 결정한 날) / `상황` / `결정` / `검토한 대안` / `결과`(얻은 것, 치른 값) / `근거`. 대안의 기록이 없으면 "기록된 대안 없음"이라고 쓴다. 코드의 클래스 이름을 들 때는 지금 있는지 확인한다.

  | 파일 | 먼저 읽을 근거 |
  |---|---|
  | `0001-external-call-outside-transaction.md` | `decisions.md` "Phase 1 구현 결정", 설계 제안서 p.7\~9, 2a 설계 |
  | `0002-inquire-instead-of-reauthorize.md` | 2a 설계 4장, `decisions.md` "Phase 2a 복구 결정", I-05 |
  | `0003-idempotency-with-mysql-constraints.md` | `decisions.md` "Phase 1 구현 결정"과 Phase 1 리뷰 반영, 5a의 멱등 범위 |
  | `0004-recovery-task-table-with-lease.md` | 2a 설계 4장, `decisions.md` "Phase 2a 복구 결정" |
  | `0005-provider-isolation-and-safe-failover.md` | 2c 설계 4장, `decisions.md` "Phase 2c 라우팅 결정" |
  | `0006-point-reserve-then-confirm.md` | 3 설계 4장, `decisions.md` "Phase 3 포인트 결정"(P1-1, `ConfirmBlock`) |
  | `0007-no-spring-batch.md` | 4a 설계 4.3, 4d 설계 4장, 5c 설계 4장 |
  | `0008-immutable-settlement-close.md` | 4c 설계 4장, `decisions.md` "Phase 4c 영업일 마감 결정" |
  | `0009-pull-forward-on-provider-recovery.md` | 5d 설계 4.1\~4.3, `decisions.md` "Phase 5d 부하·복구 결정" |
  | `0010-no-kafka-outbox-saga.md` | 설계 제안서 p.16 |

- [ ] **Step 2: `docs/adr/README.md`를 쓴다.** 목록 표(번호, 결정, 한 줄 까닭)와 설계 4.4가 정한 기술 선택 8개의 대조표(명세 / 실제 / 다르면 까닭).
- [ ] **Step 3: 확인한다.** 링크 검사 `문제 0`. 각 ADR의 결정과 대안마다 근거가 된 파일과 줄을 보고서에 표로 적는다(검토자가 대조한다).
- [ ] **Step 4: 커밋한다.** `docs: 중요한 결정 10개를 ADR로 정리`

### Task 5: 새 README와 마무리 (설계 4.1, 5)

**Files:**
- Modify: `README.md`(전부 새로), `docs/spec/decisions.md`(끝에 5e 절)

**Interfaces:**
- Consumes: Task 1~4의 문서, Task 2의 실제 시연 출력

- [ ] **Step 1: README를 설계 4.1의 여덟 절 순서로 쓴다.** 250줄 이하이고, 첫 40줄 안에 문제, 해법, 결과가 모두 나온다. 그림이 결과 표를 밀어내므로 결과를 한두 문장으로 요약해 그림보다 앞에 둔다. 그림 두 개는 `flowchart`(구성)와 `sequenceDiagram`(앱, 결제사, DB, 복구 작업. 응답 유실 → `UNKNOWN` → 조회 → `PAID`)이다. 결과 표에는 다음 다섯 줄을 싣고 원문으로 링크한다.
  - 5분 응답 유실 뒤 1분 안에 확정: 32.1%(개선 전 1회) → 100%(3회)
  - 전체 정지 5분 뒤 1분 안에 확정: 97.7%, 97.7%, 100%(목표 95%, 여유 작음)
  - 100 TPS 정상 결제 p95: 중앙값 126.4ms(목표 500ms)
  - 정산 10만 건 ②\~⑥: 중앙값 56.06초(목표 600초). ① 매입 청구의 생성·전송 전체는 따로 829.85초(1회)임을 함께 적는다
  - 중복 승인·원장 불일치: 46회 측정 모두 0건
- [ ] **Step 2: `decisions.md` 끝에 "Phase 5e 문서 결정 (2026-12-28)" 절을 더한다.** 접근 선택, 독자 가정, 옮긴 것, 시연에 앱 컨테이너를 넣은 것, 대응표에서 "없음"인 항목, 전체 확인 결과.
- [ ] **Step 3: 확인한다.** 링크 검사 `문제 0`. `wc -l README.md`가 250 이하. README의 시연 출력이 실제 출력과 같은 모양이다. 옛 README 1\~37행의 설계·계획 링크가 새 README에 모두 있다.
- [ ] **Step 4: 그림을 실제로 그려 본다(컨트롤러).** 두 mermaid를 브라우저에서 렌더링해 글자가 잘리거나 겹치지 않는지 본다.
- [ ] **Step 5: 커밋한다.** `docs: 처음 보는 사람을 위한 README로 새로 씀`

## 마무리 (컨트롤러)

- 전체 브랜치 검토 뒤 새 문서와 시연을 Codex로 리뷰받는다(3회까지).
- 사람에게 묻는 것: 푸시와 PR, 저장소 공개 여부, 5d의 측정 파일(`bench/payment/work`) 정리.
