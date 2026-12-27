"""장애를 만들고 푸는 것, 대상 시도를 고정하고 확정 시각을 읽는 것."""
import contextlib
import json
import subprocess
import sys
import threading
import time
import urllib.request

import environment
import measure

# 해제 직후에는 아직 커밋 중인 시도가 있을 수 있어 이만큼 뒤에 대상을 고른다
PICK_DELAY = 5


class Proxy:
    """Proxy.java를 띄운다. port에 0을 주면 빈 포트를 쓴다."""

    def __init__(self, port, upstream, slow_millis=3000, log=None):
        self.port = port
        self.upstream = upstream
        self.slow_millis = slow_millis
        self.log = log
        self.process = None

    def __enter__(self):
        command = [environment.java(), str(environment.HERE / 'Proxy.java'), str(self.port), self.upstream,
                   str(self.slow_millis)]
        stderr = open(self.log, 'ab') if self.log else subprocess.DEVNULL
        try:
            self.process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=stderr, text=True)
        finally:
            if self.log:
                stderr.close()
        line = self.process.stdout.readline()
        if not line.startswith('listening '):
            self.__exit__(None, None, None)
            raise SystemExit('프록시가 뜨지 않았습니다')
        self.port = int(line.split()[1])
        return self

    def __exit__(self, *exc):
        self.process.kill()
        self.process.wait()
        self.process.stdout.close()

    def _call(self, path, data=None):
        with urllib.request.urlopen(f'http://127.0.0.1:{self.port}{path}', data=data, timeout=10) as response:
            return json.load(response)

    def mode(self, name):
        """모드를 바꾸고 바뀐 순간의 호스트 시각(에포크 초)을 돌려준다."""
        return self._call(f'/__mode?name={name}', data=b'')['at'] / 1e6

    def stats(self):
        return self._call('/__stats')


@contextlib.contextmanager
def fault(kind, proxy):
    """lost(응답 유실)나 paused(전체 정지)를 건다. 돌려주는 release()는 풀고 (푼 시각, 명령에 걸린 초)를 준다.
    release를 부르지 못하고 빠져나가도, 거는 도중에 실패해도 반드시 푼다."""
    done = []

    def release():
        if not done:
            # 정지는 실제로 풀리는 순간을 알 수 없어 명령 직전 시각을 쓴다(복구 시간이 길게 나오는 쪽)
            started = time.time()
            if kind == 'lost':
                released = proxy.mode('pass')
            else:
                environment.compose('unpause', 'mock-a')
                released = started
            done.append((released, time.time() - started))
        return done[0]

    try:
        if kind == 'lost':
            proxy.mode('drop')
        else:
            environment.compose('pause', 'mock-a')
        yield release
    except BaseException:
        try:
            release()
        except (Exception, SystemExit) as error:
            # 원래 실패를 가리지 않는다. 멈추지 않은 컨테이너의 unpause는 실패한다
            print(f'장애를 풀지 못했습니다: {error}', file=sys.stderr)
        raise
    else:
        release()


# ---- 대상과 확정 시각 ----

def wait_older_transactions(released, timeout=60):
    """해제 전에 시작한 트랜잭션이 끝날 때까지 기다린다."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if environment.scalar('SELECT COUNT(*) FROM information_schema.innodb_trx '
                              f'WHERE trx_started <= FROM_UNIXTIME({released:.6f})', 'mysql') == '0':
            return
        time.sleep(1)
    raise SystemExit('해제 전에 시작한 트랜잭션이 끝나지 않아 대상을 고정할 수 없습니다')


# 결제사 이름은 바이트로 비교한다
_A = "provider = 'A' AND provider COLLATE utf8mb4_0900_bin = 'A'"


def pick(released):
    """장애를 푸는 순간에 미확정이던 A의 승인 시도 ID."""
    rows = environment.sql('SELECT id, UNIX_TIMESTAMP(created_at), status, UNIX_TIMESTAMP(updated_at) '
                           f"FROM payment_attempt WHERE {_A} AND operation = 'AUTHORIZE' ORDER BY id")
    return measure.cohort([(int(i), float(created), status, float(updated))
                           for i, created, status, updated in rows], released)


def attempts_of_payments(payment_ids):
    if not payment_ids:
        return []
    return [int(row[0]) for row in environment.sql(
        'SELECT a.id FROM payment_attempt a JOIN payment_leg g ON g.id = a.leg_id '
        f"WHERE a.provider = 'A' AND a.provider COLLATE utf8mb4_0900_bin = 'A' AND a.operation = 'AUTHORIZE' "
        f'AND g.payment_id IN ({_ids(payment_ids)}) '
        'ORDER BY a.id')]


def _ids(values):
    return ','.join(str(int(value)) for value in values)


def states(ids):
    """{id: (생성, 확정 시각 또는 None, 상태, 미전송 사유)}"""
    if not ids:
        return {}
    rows = environment.sql('SELECT id, UNIX_TIMESTAMP(created_at), status, UNIX_TIMESTAMP(updated_at), '
                           f'not_sent_reason FROM payment_attempt WHERE id IN ({_ids(ids)})')
    return {int(i): (float(created), None if status in measure.UNRESOLVED else float(updated), status,
                     None if reason == 'NULL' else reason)
            for i, created, status, updated, reason in rows}


def records(ids):
    """{id: (Mock의 상태, 기록 시각)}. 시도의 결제사 쪽 Mock에서 읽는다. 기록이 없는 시도는 빠진다."""
    if not ids:
        return {}
    rows = environment.sql(
        'SELECT a.id, m.status, UNIX_TIMESTAMP(m.created_at) FROM payment_attempt a JOIN '
        "(SELECT 'A' AS provider, request_id, status, created_at FROM mockpg.mock_authorization "
        "UNION ALL SELECT 'B', request_id, status, created_at FROM mockpg_b.mock_authorization) m "
        'ON m.provider = a.provider COLLATE utf8mb4_0900_bin AND m.request_id = a.merchant_request_id '
        f'WHERE a.id IN ({_ids(ids)})')
    return {int(i): (status, float(at)) for i, status, at in rows}


def wait_resolved(ids, deadline):
    """대상이 모두 확정되거나, deadline(에포크 초)이 지난 뒤에 시작한 조회를 한 번 볼 때까지 1초마다 본다.
    deadline보다 나중에 확정된 것은 확정 시각을 None으로 돌려준다."""
    while True:
        # 상한 전에 시작한 조회는 상한 직전의 확정을 놓칠 수 있어 마지막이 될 수 없다
        last = time.time() > deadline
        found = states(ids)
        if last or all(found[i][1] is not None for i in ids):
            break
        time.sleep(1)
    # 잠든 사이에 상한을 넘겨 확정된 것은 판정에서 미확정이다
    return {i: (created, None if resolved is not None and resolved > deadline else resolved, status, reason)
            for i, (created, resolved, status, reason) in found.items()}


def drain(timeout=600):
    """처리 중인 요청과 남은 복구가 끝나기를 기다린다. 상한까지 남으면 False다."""
    deadline = time.monotonic() + timeout
    # 앱의 결제사 응답 제한(2초)보다 길게 기다려 처리 중인 요청이 끝나게 한다
    time.sleep(3)
    while time.monotonic() < deadline:
        if environment.scalar("SELECT (SELECT COUNT(*) FROM payment_attempt WHERE status IN ('SENDING', 'UNKNOWN'))"
                              " + (SELECT COUNT(*) FROM recovery_task WHERE state = 'PENDING')") == '0':
            return True
        time.sleep(1)
    return False


class OverdueSampler:
    """1초마다 실행 시각이 지난 PENDING 작업의 수와 가장 오래된 것의 나이를 재어 최댓값을 남긴다."""

    def __init__(self):
        self.count = 0
        self.age = 0.0
        self.errors = 0
        self.stopped = threading.Event()
        self.thread = threading.Thread(target=self._run, daemon=True)

    def _run(self):
        while not self.stopped.wait(1):
            try:
                count, age = environment.sql(
                    'SELECT COUNT(*), COALESCE(MAX(TIMESTAMPDIFF(MICROSECOND, next_run_at, UTC_TIMESTAMP(6))), 0) '
                    "FROM recovery_task WHERE state = 'PENDING' AND next_run_at <= UTC_TIMESTAMP(6)")[0]
            except (Exception, SystemExit):
                self.errors += 1
                continue
            self.count = max(self.count, int(count))
            self.age = max(self.age, int(age) / 1e6)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.stopped.set()
        self.thread.join()

    def result(self):
        return {'max_overdue': self.count, 'max_overdue_age': self.age, 'failed_samples': self.errors}
