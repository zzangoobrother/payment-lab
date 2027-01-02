"""측정 환경: 배타 잠금, paylab-payment compose, MySQL, 앱 프로세스, k6, 결과에 적는 환경.

이 모듈이 만들고 지우는 것은 paylab-payment 프로젝트와 work/ 아래의 파일뿐이다.
"""
import fcntl
import hashlib
import json
import os
import pathlib
import platform
import re
import shutil
import signal
import socket
import subprocess
import time
import urllib.error
import urllib.request

import measure

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent.parent
WORK = HERE / 'work'
# 5c 측정 도구와 같은 파일이다. 두 도구가 동시에 돌지 않는다
LOCK_FILE = pathlib.Path.home() / '.cache' / 'paylab-bench' / 'lock'

PROJECT = 'paylab-payment'
APP_PORT = 18080
MANAGEMENT_PORT = 18081
PROXY_PORT = 18093
# 주문 반영 실험(order_outbox.py)의 주문 서비스와 그 앞의 프록시
ORDER_PORT = 18070
ORDER_PROXY_PORT = 18094
ORDER_URL = f'http://127.0.0.1:{ORDER_PORT}'
ORDER_HEAP = '1g'
APP_URL = f'http://127.0.0.1:{APP_PORT}'
MOCK_URL = {'A': 'http://127.0.0.1:18091', 'B': 'http://127.0.0.1:18092'}
PROXY_URL = f'http://127.0.0.1:{PROXY_PORT}'
PROMETHEUS_URL = 'http://127.0.0.1:19090'
# 측정 전용 비밀값. 호출 방향마다 다르게 준다
ORDER_CLIENT_TOKEN = 'bench-order-client'
ORDER_REGISTRATION_TOKEN = 'bench-order-registration'
PAYMENT_EVENT_TOKEN = 'bench-payment-event'
HEAP = '2g'
ORDERS = 200_000
POS_ORDERS = 20_000
MIN_FREE_BYTES = 10 * 1024 ** 3
MAX_SKEW_SECONDS = 1.0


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

def compose(*args):
    command = ['docker', 'compose', '-p', PROJECT, '-f', str(HERE / 'compose.yml'), *args]
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(f'docker compose {" ".join(args)} 실패: {result.stderr}')
    return result.stdout


def up():
    compose('up', '-d', '--wait', '--build', 'mysql', 'mock-a', 'mock-b')
    wait_mocks()


def down():
    compose('down', '-v')


def wait_mocks():
    for url in MOCK_URL.values():
        wait_http(url + '/v1/settlement-files/ready', 180)


def fresh_prometheus():
    """앞 측정의 값이 섞이지 않게 컨테이너를 새로 만든다."""
    compose('up', '-d', '--force-recreate', 'prometheus')
    wait_http(PROMETHEUS_URL + '/-/ready', 60, any_status=False)


def require_mocks(faults_off=True):
    """두 Mock이 응답해야 측정을 시작한다. 지난 측정이 멈춰 둔 채 남은 것을 여기서 거른다.
    취소 장애 주입이 켜진 채 남은 것도 거른다. 스스로 켜고 끄는 cancel-kill만 faults_off를 끈다."""
    for url in MOCK_URL.values():
        wait_http(url + '/v1/settlement-files/ready', 10)
    if faults_off:
        require_faults(False)


def require_faults(enabled):
    """두 Mock의 취소 장애 주입 API가 원하는 상태인지 본다. 켜져 있으면 빈 요청에 400, 꺼져 있으면 404다."""
    for name, url in MOCK_URL.items():
        request = urllib.request.Request(url + '/admin/cancellation-faults', data=b'{}',
                                         headers={'Content-Type': 'application/json'})
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                status = response.status
        except urllib.error.HTTPError as error:
            status = error.code
        if status != (400 if enabled else 404):
            advice = ('`bench.py up`으로 이미지를 다시 만드세요' if enabled
                      else '`bench.py up`으로 두 Mock을 기본값으로 다시 만드세요')
            raise SystemExit(f'Mock {name}의 취소 장애 주입이 {"켜지지" if enabled else "꺼지지"} 않았습니다: {status}. {advice}')


def wait_scraped(timeout=60):
    """Prometheus가 앱을 실제로 수집할 때까지 기다린다. 안 되면 알림을 볼 수 없으므로 측정을 시작하지 않는다."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if any(float(item['value'][1]) == 1 for item in measure.instant(PROMETHEUS_URL, measure.UP)):
                return
        except OSError:
            pass
        time.sleep(0.5)
    raise SystemExit(f'Prometheus가 {timeout}초 안에 앱을 수집하지 못해 측정을 시작하지 않습니다')


def wait_http(url, timeout, alive=lambda: True, any_status=True, headers=None, ready_status=None):
    """응답할 때까지 기다리고 처음 응답한 시각을 돌려준다. ready_status를 주면 그 상태 코드만 응답으로 본다."""
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if not alive():
            raise SystemExit('기다리던 프로세스가 끝났습니다. work/의 로그를 보세요')
        try:
            urllib.request.urlopen(urllib.request.Request(url, headers=headers or {}), timeout=2)
            if ready_status is None:
                return time.time()
        except urllib.error.HTTPError as error:
            if error.code == ready_status or (ready_status is None and any_status):
                return time.time()
        except OSError:
            pass
        time.sleep(0.5)
    raise SystemExit(f'응답이 없습니다: {url}')


_container = None


def mysql_command(*args):
    global _container
    if _container is None:
        _container = compose('ps', '-q', 'mysql').strip() or None
        if _container is None:
            raise SystemExit('paylab-payment의 MySQL이 없습니다. 먼저 `bench.py up`을 실행하세요')
    return ['docker', 'exec', '-i', '-e', 'MYSQL_PWD=root', _container, *args]


def sql(text, db='payment_lab'):
    """SQL을 실행하고 행 목록(문자열 목록)을 돌려준다. SQL NULL은 문자열 'NULL'이다."""
    command = mysql_command('mysql', '-uroot', '-N', '-B', '--default-character-set=utf8mb4', db)
    result = subprocess.run(command, input=text, capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(result.stderr)
    return [line.split('\t') for line in result.stdout.split('\n') if line]


def scalar(text, db='payment_lab'):
    return sql(text, db)[0][0]


def reset_databases():
    """앱 DB는 새로 만들고(앱이 뜨면서 마이그레이션한다) Mock의 기록은 비운다. 앱이 내려간 동안에만 부른다."""
    sql('DROP DATABASE IF EXISTS payment_lab;'
        'CREATE DATABASE payment_lab CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;'
        + ''.join(f'TRUNCATE TABLE {db}.mock_authorization; TRUNCATE TABLE {db}.mock_cancellation;'
                  for db in ('mockpg', 'mockpg_b'))
        # 되풀이한 측정의 binlog가 Docker 디스크를 채우지 않게 비운다
        + 'RESET BINARY LOGS AND GTIDS;', 'mysql')


def reset_order_database():
    """주문 서비스의 DB를 지운다. 서비스가 뜨면서 다시 만들고 마이그레이션한다. 서비스가 내려간 동안에만 부른다."""
    sql('DROP DATABASE IF EXISTS order_lab;', 'mysql')


def seed_orders(count=ORDERS, prefix='B-', channel='ONLINE', registered=False):
    """registered면 주문 서비스가 등록한 주문처럼 등록 식별자를 채운다. V16 전의 스키마에는 그 열이 없다."""
    column, value = (', registration_id', ', UUID()') if registered else ('', '')
    sql(f'SET SESSION cte_max_recursion_depth = {count + 1};'
        f'INSERT INTO orders (order_ref, channel, member_id, amount, created_at{column}) '
        f'WITH RECURSIVE s(n) AS (SELECT 0 UNION ALL SELECT n + 1 FROM s WHERE n < {count - 1}) '
        f"SELECT CONCAT('{prefix}', n), '{channel}', 1, 10000, UTC_TIMESTAMP(6){value} FROM s;"
        'ANALYZE TABLE orders;')


def copy_orders_to_order_service():
    """등록 식별자가 있는 결제 쪽 주문을 주문 서비스에 결제 대기로 옮긴다. 품목 없는 주문만 옮긴다."""
    sql('INSERT INTO order_lab.orders (channel, order_ref, registration_id, member_id, amount, coupon_discount, '
        'status, registered_at, created_at, updated_at) SELECT channel, order_ref, registration_id, member_id, '
        "amount, coupon_discount, 'PAYMENT_PENDING', created_at, created_at, created_at FROM payment_lab.orders "
        'WHERE registration_id IS NOT NULL;'
        'ANALYZE TABLE order_lab.orders;', 'mysql')


def seed_pos_orders():
    """매장 주문. channel 명령에서만 넣는다."""
    seed_orders(POS_ORDERS, 'P-', 'POS')


def require_free_disk():
    result = subprocess.run(mysql_command('df', '-Pk', '/var/lib/mysql'), capture_output=True, text=True)
    if result.returncode:
        raise SystemExit(f'MySQL 디스크의 여유를 읽지 못했습니다: {result.stderr}')
    free = int(result.stdout.splitlines()[-1].split()[3]) * 1024
    if free < MIN_FREE_BYTES:
        raise SystemExit(f'MySQL 데이터 디스크의 여유가 {free / 1024 ** 3:.1f} GB라 측정을 시작하지 않습니다'
                         f'({MIN_FREE_BYTES // 1024 ** 3} GB 필요)')


def clock_skew():
    """MySQL 컨테이너 시각 - 호스트 시각(초). Mock 컨테이너는 같은 VM의 시계를 쓴다."""
    before = time.time()
    database = float(scalar('SELECT UNIX_TIMESTAMP(NOW(6))', 'mysql'))
    return database - (before + time.time()) / 2


def require_clock_skew(skew):
    if abs(skew) > MAX_SKEW_SECONDS:
        raise SystemExit(f'호스트와 MySQL 컨테이너의 시계가 {skew:.3f}초 달라 측정이 무효입니다')


# ---- 앱 ----

def java():
    found = subprocess.run(['/usr/libexec/java_home', '-v', '21'], capture_output=True, text=True)
    if found.returncode:
        raise SystemExit('Java 21을 찾지 못했습니다')
    return found.stdout.strip() + '/bin/java'


def port_open(port):
    with socket.socket() as probe:
        return probe.connect_ex(('127.0.0.1', port)) == 0


def require_free_ports(ports=(APP_PORT, MANAGEMENT_PORT, PROXY_PORT)):
    for port in ports:
        if port_open(port):
            raise SystemExit(f'포트 {port}를 이미 누가 쓰고 있습니다')


# 앱의 설정이 되는 환경 변수의 이름. 도구를 돌리는 셸의 값이 측정 조건을 바꾸지 않게 물려주지 않는다.
# JVM 옵션 변수의 -D는 환경 변수로 준 설정보다 우선하므로 함께 뺀다
_APP_SETTINGS = re.compile(r'(PAYMENT|ORDER|SPRING|SERVER|MANAGEMENT)[_.]|(JAVA_TOOL|JDK_JAVA|_JAVA)_OPTIONS$',
                           re.IGNORECASE)


def app_env(**values):
    """앱에 줄 환경 변수. 부모의 앱 설정은 빼고 values를 더한다."""
    return {**{key: value for key, value in os.environ.items() if not _APP_SETTINGS.match(key)}, **values}


class App:
    """지정한 jar를 직접 띄운다. 신호는 직접 띄운 java 프로세스에만 보낸다."""

    def __init__(self, jar, log, a_url, options=(), env=None):
        # options는 실행 인자에, env는 환경 변수에 덧붙인다
        self.options = list(options)
        self.env = dict(env or {})
        self.jar = pathlib.Path(jar).resolve()
        self.log = pathlib.Path(log)
        self.a_url = a_url
        self.process = None

    def start(self):
        """띄우고 상태 점검이 처음 200이 된 시각을 돌려준다."""
        require_free_ports((APP_PORT, MANAGEMENT_PORT))
        env = app_env(
            PAYMENT_OPS_TOKEN='bench', PAYMENT_ONLINE_TOKEN='bench-on', PAYMENT_POS_TOKEN='bench-pos',
            SERVER_PORT=str(APP_PORT), MANAGEMENT_SERVER_PORT=str(MANAGEMENT_PORT),
            SPRING_DATASOURCE_URL='jdbc:mysql://localhost:13306/payment_lab?connectionTimeZone=UTC'
                                  '&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8',
            SPRING_DATASOURCE_USERNAME='paymentlab', SPRING_DATASOURCE_PASSWORD='paymentlab')
        env.update(self.env)
        # 결제사 URL은 환경 변수로 주면 이름이 소문자가 되어 기동에 실패하므로 실행 인자로 준다
        command = [java(), f'-Xmx{HEAP}', '-Dstdout.encoding=UTF-8', '-jar', str(self.jar),
                   '--spring.profiles.active=local', '--logging.charset.console=UTF-8',
                   # 고정 토큰을 쓰므로 같은 호스트에서만 닿게 한다
                   '--server.address=127.0.0.1',
                   f'--payment.gateway.providers.A.base-url={self.a_url}',
                   f'--payment.gateway.providers.B.base-url={MOCK_URL["B"]}', *self.options]
        return self._launch(command, env, f'http://127.0.0.1:{MANAGEMENT_PORT}/actuator/health', any_status=False)

    def _launch(self, command, env, ready_url, **ready):
        """프로세스를 띄우고 ready_url이 처음 응답한 시각을 돌려준다. ready는 wait_http의 응답 조건이다."""
        self.log.parent.mkdir(parents=True, exist_ok=True)
        with open(self.log, 'ab') as log:
            self.process = subprocess.Popen(command, cwd=WORK, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            return wait_http(ready_url, 120, alive=lambda: self.process.poll() is None, **ready)
        except BaseException:
            self.stop()
            raise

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

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.stop()


class OrderApp(App):
    """주문 서비스를 호스트 프로세스로 띄운다. 등록은 결제 앱(APP_URL)에 한다."""

    def __init__(self, jar, log):
        super().__init__(jar, log, None)

    def start(self):
        """띄우고 없는 주문의 조회가 처음 404가 된 시각을 돌려준다. 404는 DB까지 읽은 답이다."""
        require_free_ports((ORDER_PORT,))
        url = ('jdbc:mysql://localhost:13306/order_lab?createDatabaseIfNotExist=true&connectionTimeZone=UTC'
               '&forceConnectionTimeZoneToSession=true&characterEncoding=UTF-8')
        env = app_env(SERVER_PORT=str(ORDER_PORT),
                      ORDER_DB_URL=url, ORDER_DB_USERNAME='root', ORDER_DB_PASSWORD='root',
                      # ORDER_DB_*는 설정 파일의 자리표시자라 SPRING_DATASOURCE_*가 있으면 밀린다
                      SPRING_DATASOURCE_URL=url, SPRING_DATASOURCE_USERNAME='root', SPRING_DATASOURCE_PASSWORD='root',
                      ORDER_CLIENT_TOKEN=ORDER_CLIENT_TOKEN, ORDER_PAYMENT_EVENT_TOKEN=PAYMENT_EVENT_TOKEN,
                      PAYMENT_BASE_URL=APP_URL, PAYMENT_ORDER_REGISTRATION_TOKEN=ORDER_REGISTRATION_TOKEN)
        command = [java(), f'-Xmx{ORDER_HEAP}', '-Dstdout.encoding=UTF-8', '-jar', str(self.jar),
                   '--logging.charset.console=UTF-8', '--server.address=127.0.0.1']
        return self._launch(command, env, f'{ORDER_URL}/v1/orders/ONLINE/none',
                            headers={'X-Client-Token': ORDER_CLIENT_TOKEN}, ready_status=404)


# ---- k6 ----

class Load:
    """k6를 띄운다. 멈출 때는 SIGINT를 보내 handleSummary까지 돌게 한다."""

    def __init__(self, label, rate, seconds, warm=0, pos_rate=0, mark=False, delay=100, csv_file=None):
        self.summary_file = WORK / f'{label}.k6-summary.json'
        self.console_file = WORK / f'{label}.k6-console.log'
        self.log_file = WORK / f'{label}.k6.log'
        # 표본마다의 시각이 필요한 측정만 남긴다
        self.csv_file = csv_file
        self.env = {'RATE': str(rate), 'SECONDS': str(seconds), 'WARM': str(warm), 'BASE': APP_URL,
                    'SUMMARY': str(self.summary_file), 'POS_RATE': str(pos_rate), 'MARK': '1' if mark else '',
                    'DELAY': str(delay)}
        if csv_file:
            self.env['K6_CSV_TIME_FORMAT'] = 'unix_milli'
        self.process = None
        self.interrupted = False

    def __enter__(self):
        for path in (self.summary_file, self.console_file):
            path.unlink(missing_ok=True)
        output = ['--out', f'csv={self.csv_file}'] if self.csv_file else []
        command = ['k6', 'run', '--quiet', '--no-usage-report', '--console-output', str(self.console_file),
                   *output, str(HERE / 'load.js')]
        with open(self.log_file, 'wb') as log:
            self.process = subprocess.Popen(command, env=dict(os.environ, **self.env), stdout=log,
                                            stderr=subprocess.STDOUT)
        return self

    def wait(self, timeout):
        try:
            self.process.wait(timeout)
        except subprocess.TimeoutExpired:
            raise SystemExit(f'k6가 끝나지 않습니다. {self.log_file}를 보세요')

    def stop(self):
        if self.process.poll() is None:
            self.interrupted = True
            self.process.send_signal(signal.SIGINT)
            self.wait(90)

    def summary(self):
        if not self.summary_file.exists():
            raise SystemExit(f'k6의 요약이 없습니다. {self.log_file}를 보세요')
        return json.loads(self.summary_file.read_text())

    def result(self):
        """요약에서 뽑은 값과 k6의 종료 상태."""
        return {**measure.load_summary(self.summary()), 'k6_exit_code': self.process.returncode,
                'interrupted': self.interrupted}

    def main_started(self):
        """본 구간의 첫 요청 시각(에포크 초). 아직 없으면 None이다. mark=True로 띄운 부하만 남긴다."""
        if not self.console_file.exists():
            return None
        found = re.search(r'MAIN_STARTED (\d+)\D', self.console_file.read_text(errors='replace'))
        return int(found[1]) / 1000 if found else None

    def unknown_payments(self):
        """본문의 status가 UNKNOWN이던 응답의 결제 ID."""
        if not self.console_file.exists():
            return []
        words = self.console_file.read_text().split('UNKNOWN_ID ')[1:]
        return sorted({int(word.split('"')[0].split()[0]) for word in words})

    def __exit__(self, *exc):
        if self.process is not None and self.process.poll() is None:
            self.process.kill()
            self.process.wait()


# ---- 결과에 함께 적는 환경 ----

def jar_info(jar):
    jar = pathlib.Path(jar)
    # jar만으로는 커밋을 알 수 없다. 만들 때 옆에 <jar>.commit을 남긴다(README)
    note = jar.with_name(jar.name + '.commit')
    return {'jar': str(jar), 'jar_sha256': hashlib.sha256(jar.read_bytes()).hexdigest(),
            'jar_commit': note.read_text().strip() if note.exists() else None}


def describe(jar):
    def output(*command):
        return subprocess.run(command, capture_output=True, text=True, cwd=REPO).stdout.strip()

    return {
        'hardware': output('sysctl', '-n', 'machdep.cpu.brand_string') or platform.machine(),
        'docker': output('docker', 'info', '--format', 'CPU {{.NCPU}}, 메모리 {{.MemTotal}} bytes'),
        'mysql': scalar('SELECT CONCAT(VERSION(), ", buffer_pool ", @@innodb_buffer_pool_size, '
                        '", flush_log_at_trx_commit ", @@innodb_flush_log_at_trx_commit, '
                        '", sync_binlog ", @@sync_binlog)', 'mysql'),
        'docker_version': output('docker', 'version', '--format', '{{.Server.Version}}'),
        'k6': output('k6', 'version'),
        'heap': HEAP,
        'tool_commit': output('git', 'rev-parse', 'HEAD'),
        'tool_dirty': bool(output('git', 'status', '--porcelain', '--', 'bench/payment')),
        **jar_info(jar),
    }


def require_k6():
    if not shutil.which('k6'):
        raise SystemExit('k6가 없습니다. `brew install k6`로 설치하세요')
