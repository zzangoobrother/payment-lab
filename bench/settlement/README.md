# 정산 배치 측정 도구

정산 배치 ②~⑥(과 ①)을 별도 compose에서 실제 앱 jar로 돌려 시간·SQL 문장 수·lease 간격을 재고, 두 jar의 결과가 같은지 비교한다. 설계는 `docs/superpowers/specs/2026-12-26-phase5c-batch-100k-design.md` 6장이다.

필요한 것은 Docker, Python 3(표준 라이브러리만), Java 21이다(macOS의 `/usr/libexec/java_home -v 21`로 찾는다). 앱 코드와 Gradle 빌드에는 들어가지 않는다.

## 실행법

저장소 루트에서 실행한다.

```bash
B=bench/settlement/bench.py
python3 $B up
python3 $B prepare normal --rows 4000 --jar bench/settlement/work/base.jar
python3 $B replay normal --rows 4000 --jar bench/settlement/work/base.jar --label base-normal
# 비교할 jar로 같은 덤프를 다시 돌린다
python3 $B replay normal --rows 4000 --jar build/libs/payment-lab-0.0.1-SNAPSHOT.jar --label new-normal
python3 $B compare base-normal new-normal
python3 $B down
```

`compare`는 두 캡처를 만든 jar의 `jar_sha256`을 한 줄로 보이고(같아도 비교한다), 다르면 첫 차이 20개를 보이고 1로 끝난다. 확정 행은 항목 안의, 거래·매입 레코드는 파일 안의, 회차의 대상과 항목은 회차 안의 저장 순서도 비교한다. SQL `NULL`과 문자열 `NULL`은 다른 값이다. 두 캡처의 입력, 건수, 영업일이 다르면 비교하지 않고 1로 끝난다.

`--label`과 `compare`의 이름은 영문·숫자·`-`·`_` 1~64자다. 측정 명령은 `--rows`와 시각 검사를 통과한 뒤에 같은 `--label`의 옛 캡처와 결과를 지우고 성공했을 때만 새로 남긴다(검산 실패, 날짜 변경, 중단이면 남지 않는다). 검사에서 거부된 명령은 아무 파일도 지우지 않는다. jar 파일, 되돌릴 덤프(오늘 만든 것), 앱 포트, MySQL 응답도 지우기 전에 확인한다. `prepare`의 결과(`results/prepare/INPUT-N.json`)도 같다. 실패하거나 중단된 덤프도 남지 않고, `prepare`는 시작할 때 만들려는 이름의 옛 덤프를 지운다. `normal`과 `mismatch`의 `replay`와 `kill-test`는 검산(B-3)도 해서 어긋나면 1로 끝난다. `normal`의 검산은 항목의 환불 합계가 0이고 순매입액이 원장에서 직접 합한 값인지도 본다. 마감 행은 매입 결과, 청구, 원장을 거쳐 원장 ID·결제 ID·금액·ID가 원천과 같은지 본다(`mismatch`는 A만 보고, 그 전에 A의 마감 행이 0.46N건이고 B가 0건인지 확인한다). 마감 행의 청구는 `ACCEPTED`, 매입 결과는 `ACQUIRED`, 행은 `counted`이고 `exclusion`이 없어야 하며, `normal`은 전체 매입 결과 수가 보낸 청구 수와 같아야 한다. 캡처는 표의 행을 모두 담지 못하거나 가리키는 매입 결과·조정이 없으면 실패한다.

개선 전 jar(`work/base.jar`)는 `6a26c2d`를 worktree로 꺼내 `./gradlew --offline bootJar`로 만든다.

```bash
git worktree add /tmp/base 6a26c2d
(cd /tmp/base && ./gradlew --offline bootJar)
mkdir -p bench/settlement/work && cp /tmp/base/build/libs/payment-lab-0.0.1-SNAPSHOT.jar bench/settlement/work/base.jar
git worktree remove --force /tmp/base
```

## 명령

`--rows`는 카드 원장 수이고 200의 배수다(`two-day`는 4000 고정). `INPUT`은 `normal`, `two-day`, `mismatch`다.

| 명령 | 하는 일 |
|---|---|
| `up` / `down` | `paylab-bench`를 띄운다 / 컨테이너와 그 볼륨을 지운다 |
| `prepare INPUT --rows N --jar J [--fast]` | 입력을 만들어 ① 전(`INPUT-N-before`)과 뒤(`INPUT-N-after`)를 덤프한다. `mismatch`는 그날의 `normal-N-after`가 있어야 하고 `after`만 만든다. `--fast`는 `normal`의 ①을 SQL로 채운다. `--fast`가 아니면 ①의 결제사별 시간, lease 간격, 생성 시간을 `results/prepare/INPUT-N.json`에 남긴다. `sql_per_row`는 그 결제사의 청구할 원장 수로 나눈 값이다 |
| `replay INPUT --rows N --jar J --label L [--lease 10m]` | `after`를 되돌려 ②~⑥. 4천 건 이하는 ⑤를 두 번 돌린다 |
| `create-only INPUT --rows N --jar J --label L` | `before`를 되돌려 Mock을 멈추고 ①(B-4a). 결제사별 측정을 `results/L.json`에 남긴다. `normal`과 `two-day`만 `before`가 있다 |
| `compare L1 L2 [--without-runs]` | 두 캡처 비교. `--without-runs`는 실행 기록을 뺀다 |
| `kill-test INPUT --rows N --jar J --stage 4\|5\|6 --label L` | 그 단계 도중에 `SIGKILL`하고 lease 1분이 지난 뒤 끝까지 돌린다(B-6, B-6a). ⑥은 마감 청크를 1로 준다. 죽인 직후 정말 도중이었는지 확인한다(④ 적재 중인 파일이 남음, ⑤ 대사 실행이 `RUNNING`, ⑥ `INCLUDED` 대상에 처리 완료와 미처리가 모두 있음). 놓쳤으면 덤프를 되돌려 다시 하고 5번 모두 놓치면 실패다. ⑥은 `INCLUDED` 대상이 둘 이상인 입력이어야 한다. 비교할 때는 `--without-runs`를 쓴다 |
| `issue-heavy --rows N --jar J --label L` | `normal-N-after`로 수동 종결 이슈가 최대 1만 건인 대사, B의 파일이 없는 대사와 풀리는 대사를 잰다(B-13) |

## 걸리는 시간

4천 건, 개선 전 jar, Apple M2 Pro에서 잰 것이다. 건수가 늘거나 jar가 다르면 달라진다.

| 명령 | 걸린 시간 |
|---|---|
| `up` | 이미지와 컨테이너가 없으면 빌드를 포함해 몇 분(정확히 재지 않았다) |
| `prepare normal` | 약 50초(①을 실제로 돌린다) |
| `prepare mismatch` | 약 5초 |
| `prepare two-day` | 약 70초 |
| `replay normal` | 약 3분 10초(②\~⑥ 합계 176\~180초) |
| `replay mismatch` | 약 2분 55초(②\~⑥ 합계 164\~165초) |
| `replay two-day` | 약 2분(②\~⑥ 합계 109\~112초) |
| `create-only` | 약 15초 |
| `compare` | 1초 미만 |
| `kill-test` | 약 4분(`replay` 시간에 lease 1분 대기를 더한 것) |
| `issue-heavy` | 4천 건으로는 재지 않았다. 400건은 약 40초. 10만 건은 명령 전체가 아니라 대사 시간만 적었다([측정 결과](../../docs/performance/phase5c-settlement-batch.md)의 B-13) |

B-4 비교 기준을 처음부터 만드는 전체(입력 셋의 `prepare`, `replay` 두 번씩, `create-only` 두 번씩)는 약 20분이다.

## 만들고 지우는 것

- compose 프로젝트 `paylab-bench`(컨테이너, 볼륨 `paylab-bench_bench-data`, Mock 이미지). 포트는 MySQL 13306, Mock 18091·18092, 앱 18080, 관리 18081이다. 개발용 compose의 컨테이너·볼륨·포트는 쓰지 않는다.
- `down`은 컨테이너와 볼륨을 지운다. 이미지는 남는다.
- `work/`(커밋하지 않는다): `base.jar`, `dumps/`(SQL 덤프와 그 정보), `captures/`(비교 대상), `results/`(단계별 측정과 환경. `tool_commit`은 jar가 아니라 측정 도구가 있는 저장소의 커밋이다), `app.log`, `gc.log`.
- `~/.cache/paylab-bench/lock`: 잠금 파일. 저장소 밖에 있다.
- 앱은 명령마다 `127.0.0.1`에만 열어 직접 띄우고 끝낼 때 내린다. 측정하는 동안 `caffeinate`로 잠들지 않게 한다.
- `prepare`는 `paylab-bench`의 세 DB를 비우고, 덤프 복원은 그 DB를 지우고 다시 만든다.

## 제한

- **디스크:** 덤프 복원과 seed는 MySQL의 binlog에도 쌓여 Docker 디스크를 채운다. 도구는 덤프를 만든 뒤와 되돌린 뒤에 자기 MySQL의 binlog를 비운다(`RESET BINARY LOGS AND GTIDS`). 측정하는 동안 binlog 기록은 켠 채다. MySQL 데이터 디스크의 여유가 10 GB 미만이면 측정을 시작하지 않는다. 측정 중에 COMMIT이 60초 넘게 `waiting for handler commit`에 멈추면(디스크가 가득 차면 오류 없이 멈춘다) 중단한다.
- **자정:** 앱과 Mock이 실제 시계를 쓴다. 한국 시간 21:00부터는 측정(`prepare`, `replay`, `create-only`, `kill-test`, `issue-heavy`)을 시작하지 않고, 도중에 날짜가 바뀌면 무효로 끝낸다.
- **덤프는 만든 날에만** 되돌릴 수 있다. 날짜가 바뀌면 `prepare`부터 다시 한다. 캡처 비교의 기준(`base-*`)도 같은 날의 덤프에서 나온 것끼리만 맞는다.
- 한 번에 명령 하나만 DB와 컨테이너를 만진다(`~/.cache/paylab-bench/lock`, `up`·`down` 포함). 다른 worktree에서 실행해도 같은 잠금이다. `compare`는 파일만 읽으므로 잠그지 않는다. 측정하는 동안 Gradle 테스트를 돌리지 않는다.
- 두 jar의 비교는 같은 `after` 덤프의 `replay` 둘로 한다. jar마다 ①을 돌리면 Mock이 만드는 ID가 달라진다.
- ①의 생성 시간(`create_sec`)은 실행 시작부터 실행 요약에 생성 건수(`created`·`netted`·`deferred`)가 처음 보인 때(청구 생성 커밋)까지이고 아래와 같이 관측 간격을 더한다. 실행 중에 보지 못하면 비운다.
- lease 간격과 마감 준비 시간은 0.5초마다 본 값에 가장 긴 관측 간격을 더한 것이다. 준비 중인 회차를 한 번도 못 보면 준비 시간은 비운다.
- 시간은 개발용 노트북의 값이며 운영 성능을 뜻하지 않는다.

## 단위 테스트

```bash
cd bench/settlement && python3 -m unittest -v
```
