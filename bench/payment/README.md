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
| `load --rps 10\|50\|100 [--warm 15] [--seconds 120]` | 프록시 없이 정상 부하 | L-1 | 10초 부하가 35초 |
| `soak` | 100 TPS를 12분 | A-1 | 약 14분(추정) |
| `recover --fault lost\|paused --seconds N [--quiet]` | 20 TPS 20초 → 장애 N초 → 풀고 판정. `--quiet`는 풀기 직전에 부하를 끊는다 | R-1, R-2, R-4, C-1 | 10초 장애가 약 60초, 60초 장애가 114초 |
| `single --seconds N` | 장애 중에 결제 한 건만 보내고 푼다 | R-3 | 10초 장애가 37초 |
| `restart` | 100 TPS 10초째에 앱을 `SIGKILL`하고 같은 jar로 다시 띄운다 | R-5 | 36초 |
| `backlog --rows 400` | SQL로 밀린 미확정을 넣고 앱을 띄운다. `NO_RESPONSE`를 읽는 jar(Phase 5d 개선 후)만 된다 | R-6 | 재지 않았다 |
| `slow` | A 요청의 20%만 응답을 3초 늦추고 100 TPS를 60초 | P-1 | 108초 |
| `audit` | 지금 DB에 검산만 한다. 아무것도 초기화하지 않고 앱이 없어도 된다 | 6.1 | 몇 초 |

걸리는 시간은 개선 전 jar를 Apple M2 Pro에서 한 번씩 돌린 값이다. 알림을 읽기 전에 30초를 기다리는 단계를 넣기 전에 잰 것이라 측정 명령마다 30초를 더한다. 장애가 길거나 확정이 늦으면 판정 대기(최대 10분)와 검산 전의 남은 복구 대기(최대 10분)만큼 늘어난다.

종료 코드는 측정이 유효하고 검산을 통과하면 0, 아니면 1이다. **목표를 채웠는지는 종료 코드가 아니라 결과의 `verdict.passed`로 본다.** `audit`은 맞으면 0, 어긋나면 그 행의 ID를 보이고 1이다.

## 만들고 지우는 것

- compose 프로젝트 `paylab-payment`: MySQL(13306), Mock A·B(18091·18092), Prometheus(19090), 볼륨 `paylab-payment_payment-data`, Mock 이미지. 개발용 compose와 5c의 `paylab-bench`는 건드리지 않는다. `down`은 컨테이너와 볼륨을 지우고 이미지는 남긴다.
- **측정 명령은 시작할 때 `payment_lab` DB를 새로 만들고 두 Mock의 승인·취소 기록을 비운 뒤 주문 20만 건을 넣는다.** 앞 측정의 DB를 더 보려면 다음 측정 전에 본다.
- Prometheus는 측정마다 컨테이너를 새로 만든다. 저장소는 tmpfs다.
- 앱(18080, 관리 18081, 힙 2GB)과 프록시(18093)는 `127.0.0.1`에만 열어 명령마다 띄우고 끝낼 때 내린다. 측정하는 동안 `caffeinate`로 잠들지 않게 한다.
- `bench/payment/work/`(커밋하지 않는다): jar, 결과, label마다의 앱·k6·프록시 로그.
- `~/.cache/paylab-bench/lock`: 5c 도구와 같이 쓰는 잠금 파일. 두 도구는 동시에 돌지 않는다.
- MySQL 데이터 디스크의 여유가 10GB 미만이면 측정을 시작하지 않는다.

## 프록시가 하는 일

`Proxy.java`는 결제사 A 앞에 선다(`load`와 `soak`은 거치지 않는다). 상태 코드, 본문, `Content-Type`을 그대로 전달한다.

| 모드 | 동작 |
|---|---|
| `pass` | 그대로 전달한다 |
| `drop` | 결제사에 전달해 답까지 받은 뒤 클라이언트에는 아무것도 보내지 않는다(120초 뒤 연결만 닫는다). 모드를 바꿔도 이때 받은 요청에는 답하지 않는다 |
| `slow` | **요청마다** 20% 확률로 답을 3초 늦춘다 |

`POST /__mode?name=…`은 모드를 바꾸고 바뀐 시각(에포크 마이크로초)을 돌려주며, `GET /__stats`는 모드별 요청 수와 늦춘 수를 준다. `--fault paused`는 프록시가 아니라 `docker compose pause mock-a`로 만든다.

## 결과와 판정

`results/<label>.json`에는 명령과 인자, 환경(하드웨어, Docker, MySQL, k6, 힙, jar의 SHA-256과 커밋, 도구의 커밋), 시작할 때의 `payment` 행 수, 호스트와 MySQL 컨테이너의 시계 차이, k6 요약, 판정, 검산, 복구 적체의 최댓값, 회로 전이, 알림 구간과 알림 식의 최댓값이 들어간다.

- 버려진 요청이 있거나 시계가 1초 넘게 다르면 무효다.
- 복구 시간은 DB의 시도 확정 시각에서 "장애를 푼 시각과 Mock이 기록한 시각 중 늦은 쪽"을 뺀 값이다. `paused`는 풀리는 순간을 알 수 없어 `unpause` 명령 직전 시각을 쓴다(실제보다 길게 나오는 쪽).
- `restart`처럼 앱이 내려간 구간이 있거나 1분이 안 되는 측정은 Prometheus의 수집이 몇 번뿐이라 알림 수치를 근거로 쓰지 않는다.

## 단위 테스트

```bash
cd bench/payment && python3 -m unittest -v
```

Docker 없이 돈다. 프록시 테스트만 Java 21이 필요하다.
