"""측정 환경: 시각 제한, 배타 잠금, paylab-bench compose, MySQL, 덤프, 앱 프로세스.

이 모듈이 만들고 지우는 것은 paylab-bench 프로젝트와 work/ 아래의 파일뿐이다.
"""
import fcntl
import hashlib
import io
import json
import os
import pathlib
import platform
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ElementTree
from datetime import datetime, timedelta, timezone

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent.parent
WORK = HERE / 'work'
DUMPS = WORK / 'dumps'
# compose 프로젝트는 저장소(worktree)가 달라도 하나이므로 잠금도 사용자 단위의 한 곳이다
LOCK_FILE = pathlib.Path.home() / '.cache' / 'paylab-bench' / 'lock'

KST = timezone(timedelta(hours=9))
PROJECT = 'paylab-bench'
DATABASES = ('payment_lab', 'mockpg', 'mockpg_b')
MOCK_DB = {'A': 'mockpg', 'B': 'mockpg_b'}
APP_PORT = 18080
MANAGEMENT_PORT = 18081
MOCK_URL = {'A': 'http://localhost:18091', 'B': 'http://localhost:18092'}
HEAP = '2g'
DATA_DIR = '/var/lib/mysql'
# MySQL 데이터 디스크가 이보다 적게 남으면 측정을 시작하지 않는다
MIN_FREE_BYTES = 10 * 1024 ** 3
# 커밋이 이보다 오래 멈춰 있으면 디스크가 가득 찬 것으로 본다. 가득 차면 COMMIT은 오류 없이 끝나지 않는다
STALL_SECONDS = 60
WATCH_SECONDS = 10
XML_NIL = '{http://www.w3.org/2001/XMLSchema-instance}nil'


def now_kst():
    return datetime.now(KST)


def today(now=None):
    return (now or now_kst()).astimezone(KST).date().isoformat()


def can_start(now):
    """자정(한국 시간)까지 3시간 넘게 남았을 때만 측정을 시작한다. 21:00부터는 시작하지 않는다."""
    local = now.astimezone(KST)
    midnight = (local + timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
    return midnight - local > timedelta(hours=3)


class Day:
    """측정 하나의 날짜. 도중에 날짜가 바뀌면 그 측정은 무효다."""

    def __init__(self):
        now = now_kst()
        if not can_start(now):
            raise SystemExit('자정까지 3시간이 남지 않아 측정을 시작하지 않습니다(한국 시간 21:00 이전에 시작하세요)')
        self.started = today(now)
        self.business_date = (now.date() - timedelta(days=1)).isoformat()

    def check(self):
        if today() != self.started:
            raise SystemExit(f'측정 도중에 날짜가 바뀌어 무효입니다(시작일 {self.started})')


def lock():
    """LOCK_FILE을 배타로 잡는다. 돌려준 파일을 프로세스가 끝날 때까지 들고 있어야 한다."""
    LOCK_FILE.parent.mkdir(parents=True, exist_ok=True)
    handle = open(LOCK_FILE, 'a')
    try:
        fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        handle.close()
        raise SystemExit('다른 측정이 돌고 있습니다')
    return handle


# ---- compose와 MySQL ----

def compose(*args, capture=False):
    command = ['docker', 'compose', '-p', PROJECT, '-f', str(HERE / 'compose.yml'), *args]
    result = subprocess.run(command, capture_output=capture, text=True)
    if result.returncode:
        raise SystemExit(f'docker compose {" ".join(args)} 실패: {result.stderr or ""}')
    return result.stdout


def up():
    compose('up', '-d', '--wait', '--build')
    wait_mocks()


def down():
    compose('down', '-v')


def wait_mocks():
    for url in MOCK_URL.values():
        wait_http(url + '/v1/settlement-files/ready', 180)


def wait_http(url, timeout, alive=lambda: True, any_status=True):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not alive():
            raise SystemExit('기다리던 프로세스가 끝났습니다. work/app.log를 보세요')
        try:
            urllib.request.urlopen(url, timeout=2)
            return
        except urllib.error.HTTPError:
            if any_status:
                return
        except OSError:
            pass
        time.sleep(0.5)
    raise SystemExit(f'응답이 없습니다: {url}')


_container = None


def mysql_container():
    global _container
    if _container is None:
        _container = compose('ps', '-q', 'mysql', capture=True).strip()
        if not _container:
            raise SystemExit('paylab-bench의 MySQL이 없습니다. 먼저 `bench.py up`을 실행하세요')
    return _container


def mysql_command(*args):
    return ['docker', 'exec', '-i', '-e', 'MYSQL_PWD=root', mysql_container(), *args]


def mysql_client(*args):
    return mysql_command('mysql', '-uroot', '-N', '-B', '--default-character-set=utf8mb4', *args)


def sql(text, db='payment_lab'):
    """SQL을 실행하고 행 목록(문자열 목록)을 돌려준다."""
    result = subprocess.run(mysql_client(db), input=text, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr)
    return [line.split('\t') for line in result.stdout.split('\n') if line]


def sql_rows(text, db='payment_lab'):
    """조회 결과를 행마다 {컬럼: 값}으로 돌려준다. XML로 받아 SQL NULL(None)과 문자열 'NULL'을 구분한다."""
    command = [part for part in mysql_client('--xml', db) if part not in ('-N', '-B')]
    result = subprocess.run(command, input=text.encode(), capture_output=True)
    if result.returncode:
        raise SystemExit(result.stderr.decode())
    if not result.stdout.strip():
        return []
    rows = []
    for _, element in ElementTree.iterparse(io.BytesIO(result.stdout)):
        if element.tag == 'row':
            rows.append({field.get('name'): None if field.get(XML_NIL) == 'true' else field.text or ''
                         for field in element})
            element.clear()
    return rows


def scalar(text, db='payment_lab'):
    return sql(text, db)[0][0]


def analyze():
    for db in DATABASES:
        tables = [row[0] for row in sql(
            f"SELECT table_name FROM information_schema.tables WHERE table_schema = '{db}'")]
        if tables:
            sql(f'ANALYZE TABLE {",".join(tables)}', db)


# ---- 디스크 ----

def reset_binlogs():
    """도구의 MySQL에서 binlog를 비운다. 덤프를 되돌리거나 seed한 내용이 쌓여 Docker 디스크를 채운다.
    측정 조건은 같아야 하므로 binlog 기록 자체는 끄지 않는다."""
    sql('RESET BINARY LOGS AND GTIDS', 'mysql')


def free_bytes():
    """MySQL 데이터 디렉터리가 있는 파일 시스템의 남은 바이트."""
    result = subprocess.run(mysql_command('df', '-Pk', DATA_DIR), capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(f'MySQL 디스크의 여유를 읽지 못했습니다: {result.stderr}')
    return int(result.stdout.splitlines()[-1].split()[3]) * 1024


def require_free_disk():
    free = free_bytes()
    if free < MIN_FREE_BYTES:
        raise SystemExit(f'MySQL 데이터 디스크의 여유가 {free / 1024 ** 3:.1f} GB라 측정을 시작하지 않습니다'
                         f'({MIN_FREE_BYTES // 1024 ** 3} GB 필요). `bench.py down` 뒤 `up`으로 도구의 볼륨을 '
                         '비우거나 Docker 디스크를 늘리세요')


def stalled_commits():
    """STALL_SECONDS보다 오래 커밋에 멈춰 있는 연결의 수."""
    return int(scalar("SELECT COUNT(*) FROM performance_schema.processlist "
                      f"WHERE STATE = 'waiting for handler commit' AND TIME > {STALL_SECONDS}", 'mysql'))


def interrupt_main():
    """막혀 있는 HTTP 호출이나 자식 프로세스 대기를 끊는다. bench.py의 SIGTERM 처리기가 finally를 돌린다."""
    signal.pthread_kill(threading.main_thread().ident, signal.SIGTERM)


class CommitWatch:
    """측정하는 동안 커밋이 멈췄는지 본다. 멈췄으면 이유를 알리고 한 번 on_stall을 부른다."""

    def __init__(self, on_stall=interrupt_main, interval=WATCH_SECONDS):
        self.on_stall = on_stall
        self.interval = interval
        self.stopped = threading.Event()
        self.thread = threading.Thread(target=self._watch, daemon=True)

    def _watch(self):
        while not self.stopped.wait(self.interval):
            try:
                if not stalled_commits():
                    continue
                free = f'{free_bytes() / 1024 ** 3:.1f} GB'
            except (Exception, SystemExit) as error:
                print(f'커밋 정지 확인 실패: {error}', file=sys.stderr, flush=True)
                continue
            print(f'MySQL의 COMMIT이 {STALL_SECONDS}초 넘게 멈춰 있어 중단합니다. Docker 디스크가 가득 찼는지 '
                  f'보세요(데이터 디스크 여유 {free})', file=sys.stderr, flush=True)
            self.on_stall()
            return

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *exc):
        self.stopped.set()
        self.thread.join()


# ---- 덤프 ----

def discard_dump(name):
    """정보 파일부터 지운다. 정보 파일이 없는 덤프는 없는 덤프다."""
    for suffix in ('.json', '.sql', '.sql.tmp'):
        (DUMPS / f'{name}{suffix}').unlink(missing_ok=True)


def dump(name, day, **meta):
    """임시 파일에 받아 끝난 뒤에 이름을 바꾼다. 실패하거나 중단되면 그 이름의 덤프는 남지 않는다."""
    DUMPS.mkdir(parents=True, exist_ok=True)
    command = mysql_command('mysqldump', '-uroot', '--single-transaction', '--hex-blob', '--no-tablespaces', '--set-gtid-purged=OFF',
                            '--default-character-set=utf8mb4', '--add-drop-database', '--databases', *DATABASES)
    discard_dump(name)
    partial = DUMPS / f'{name}.sql.tmp'
    try:
        with open(partial, 'wb') as out:
            if subprocess.run(command, stdout=out).returncode:
                raise SystemExit(f'덤프 실패: {name}')
        partial.rename(DUMPS / f'{name}.sql')
    finally:
        partial.unlink(missing_ok=True)
    info = {'made': day.started, 'day': day.business_date, **meta}
    (DUMPS / f'{name}.json').write_text(json.dumps(info, ensure_ascii=False))
    # 덤프 뒤에 이어지는 측정 전에 seed가 남긴 binlog를 비운다
    reset_binlogs()


def dump_info(name, now=None):
    """덤프의 정보를 읽는다. 만든 날이 아니면 거부한다."""
    path = DUMPS / f'{name}.json'
    if not path.exists():
        raise SystemExit(f'덤프가 없습니다: {name}. 먼저 prepare를 실행하세요')
    body = DUMPS / f'{name}.sql'
    if not body.is_file() or not body.stat().st_size:
        raise SystemExit(f'덤프 본문이 없거나 비었습니다: {name}. 먼저 prepare를 실행하세요')
    info = json.loads(path.read_text())
    if info['made'] != today(now):
        raise SystemExit(f'덤프 {name}은 {info["made"]}에 만들었습니다. 만든 날에만 되돌릴 수 있으니 prepare부터 다시 하세요')
    return info


def mysql_load(path):
    with open(path, 'rb') as source:
        result = subprocess.run(mysql_client(), stdin=source, capture_output=True)
    if result.returncode:
        raise SystemExit(result.stderr.decode())


def restore(name, now=None):
    info = dump_info(name, now)
    mysql_load(DUMPS / f'{name}.sql')
    analyze()
    reset_binlogs()
    return info


# ---- 앱 ----

def java():
    found = subprocess.run(['/usr/libexec/java_home', '-v', '21'], capture_output=True, text=True)
    if found.returncode:
        raise SystemExit('Java 21을 찾지 못했습니다')
    return found.stdout.strip() + '/bin/java'


def port_open(port):
    with socket.socket() as probe:
        return probe.connect_ex(('127.0.0.1', port)) == 0


def require_free_ports():
    for port in (APP_PORT, MANAGEMENT_PORT):
        if port_open(port):
            raise SystemExit(f'포트 {port}를 이미 누가 쓰고 있습니다')


class App:
    """지정한 jar를 직접 띄운다. 신호는 직접 띄운 java 프로세스에만 보낸다."""

    def __init__(self, jar, lease='10m', extra=()):
        self.jar = pathlib.Path(jar).resolve()
        self.lease = lease
        self.extra = list(extra)
        self.process = None

    def __enter__(self):
        require_free_ports()
        if not self.jar.exists():
            raise SystemExit(f'jar가 없습니다: {self.jar}')
        env = dict(os.environ,
                   PAYMENT_OPS_TOKEN='bench', PAYMENT_ONLINE_TOKEN='bench-on', PAYMENT_POS_TOKEN='bench-pos',
                   SERVER_PORT=str(APP_PORT), MANAGEMENT_SERVER_PORT=str(MANAGEMENT_PORT),
                   SPRING_DATASOURCE_URL='jdbc:mysql://localhost:13306/payment_lab?connectionTimeZone=UTC'
                                         '&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8',
                   SPRING_DATASOURCE_USERNAME='paymentlab', SPRING_DATASOURCE_PASSWORD='paymentlab')
        # 결제사 URL은 환경 변수로 주면 이름이 소문자가 되어 기동에 실패하므로 실행 인자로 준다
        command = [java(), f'-Xmx{HEAP}', '-Xlog:gc:gc.log', '-jar', str(self.jar), '--spring.profiles.active=local',
                   # 고정 토큰을 쓰므로 같은 호스트에서만 닿게 한다
                   '--server.address=127.0.0.1',
                   f'--payment.gateway.providers.A.base-url={MOCK_URL["A"]}',
                   f'--payment.gateway.providers.B.base-url={MOCK_URL["B"]}',
                   f'--settlement.job.lease={self.lease}', *self.extra]
        WORK.mkdir(parents=True, exist_ok=True)
        with open(WORK / 'app.log', 'ab') as log:
            self.process = subprocess.Popen(command, cwd=WORK, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            # 측정하는 동안 잠들지 않게 한다. java가 끝나면 caffeinate도 끝난다
            if shutil.which('caffeinate'):
                subprocess.Popen(['caffeinate', '-i', '-w', str(self.process.pid)])
            wait_http(f'http://127.0.0.1:{MANAGEMENT_PORT}/actuator/health', 120,
                      alive=lambda: self.process.poll() is None, any_status=False)
        except BaseException:
            self.stop()
            raise
        return self

    def kill(self):
        self.process.send_signal(signal.SIGKILL)
        self.process.wait()

    def stop(self):
        if self.process is None or self.process.poll() is not None:
            return
        self.process.terminate()
        try:
            self.process.wait(30)
        except subprocess.TimeoutExpired:
            self.kill()

    def __exit__(self, *exc):
        self.stop()


# ---- 결과에 함께 적는 환경 ----

def jar_sha256(jar):
    return hashlib.sha256(pathlib.Path(jar).read_bytes()).hexdigest()


def describe(jar):
    def output(*command):
        result = subprocess.run(command, capture_output=True, text=True, cwd=REPO)
        return result.stdout.strip()

    return {
        'hardware': output('sysctl', '-n', 'machdep.cpu.brand_string') or platform.machine(),
        'docker': output('docker', 'info', '--format', 'CPU {{.NCPU}}, 메모리 {{.MemTotal}} bytes'),
        'mysql': scalar('SELECT CONCAT(VERSION(), ", buffer_pool ", @@innodb_buffer_pool_size, '
                        '", flush_log_at_trx_commit ", @@innodb_flush_log_at_trx_commit, '
                        '", sync_binlog ", @@sync_binlog)'),
        'heap': HEAP,
        # jar를 만든 커밋이 아니라 측정 도구가 있는 저장소의 커밋이다
        'tool_commit': output('git', 'rev-parse', 'HEAD'),
        'jar': str(jar),
        'jar_sha256': jar_sha256(jar),
    }
