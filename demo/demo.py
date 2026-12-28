"""결제사 응답이 사라져도 이중 승인 없이 확정되는 것을 보여 주고, 결과를 스스로 검사하는 시연.

    python3 demo/demo.py [--keep]

필요한 것: Docker, JDK 21, Python 3.9 이상. 만들고 지우는 것은 compose 프로젝트 paylab-demo뿐이다.
종료 코드: 성공 0, 검사 실패나 준비 실패 1, 중단 130.
"""
import argparse
import http.client
import json
import os
import pathlib
import secrets
import signal
import socket
import subprocess
import sys
import time
import unicodedata
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
REPO = HERE.parent
PROJECT = 'paylab-demo'
PORT = 28080
BASE_URL = f'http://127.0.0.1:{PORT}'
MEMBER_ID = 1
COMPOSE = ['docker', 'compose', '-p', PROJECT, '-f', str(HERE / 'compose.yml')]
# Ctrl+C, 종료 요청, 터미널 창 닫기
SIGNALS = (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)
DOWN = ['down', '-v', '--rmi', 'local', '--remove-orphans']
# 환경 변수의 프록시 설정과 상관없이 내 컴퓨터의 앱에 바로 보낸다
HTTP = urllib.request.build_opener(urllib.request.ProxyHandler({}))


class DemoFailure(Exception):
    """검사 실패나 준비 실패. 메시지를 그대로 보여 준다."""


def main(argv=None):
    parser = argparse.ArgumentParser(description='응답이 사라진 결제가 이중 승인 없이 확정되는지 보여 주는 시연')
    parser.add_argument('--keep', action='store_true', help='끝난 뒤 컨테이너를 남긴다')
    keep = parser.parse_args(argv).keep
    for number in SIGNALS:
        signal.signal(number, interrupt)
    try:
        require_docker()
        say('앞에서 남은 시연 컨테이너를 확인하는 중')
        run([*COMPOSE, *DOWN], '앞의 시연 컨테이너 지우기')
        require_free_port()
    except DemoFailure as failure:
        say(str(failure))
        return 1
    except KeyboardInterrupt:
        say('\n중단했습니다')
        return 130

    # 여기부터는 어떻게 끝나든 만든 것을 정리한다
    code = 1
    try:
        # 비밀값은 컨테이너를 만들 때 정해지므로 띄우기 전에 만든다. 파일에 쓰거나 출력하지 않는다
        token = secrets.token_hex(16)
        start(dict(os.environ, DEMO_ONLINE_TOKEN=token))
        scenes(token)
        say('\n모든 검사를 통과했습니다')
        code = 0
    except DemoFailure as failure:
        say(f'\n{failure}')
    except KeyboardInterrupt:
        say('\n중단했습니다')
        code = 130
    finally:
        if keep:
            explain_keep()
        elif not clean_up():
            code = 1
    return code


# ---- 준비와 정리 ----

def require_docker():
    try:
        subprocess.run(['docker', 'version'], capture_output=True, check=True, timeout=5)
    except (OSError, subprocess.SubprocessError):
        raise DemoFailure('Docker가 응답하지 않습니다. Docker Desktop을 켠 뒤 다시 실행하세요')


def require_free_port():
    with socket.socket() as probe:
        if probe.connect_ex(('127.0.0.1', PORT)) == 0:
            raise DemoFailure(f'{PORT} 포트가 사용 중입니다. 그 포트를 비운 뒤 다시 실행하세요')


def start(env):
    """jar를 만들고 컨테이너를 띄운 뒤, 앱이 인증을 요구하며 응답할 때까지 기다린다."""
    say('jar를 만드는 중 (처음에는 몇 분 걸립니다)')
    run(['./gradlew', ':bootJar', ':mock-gateway:bootJar'], 'jar 빌드')
    say('MySQL, Mock 결제사 A·B, 앱을 띄우는 중 (처음에는 이미지를 받느라 몇 분 걸립니다)')
    run([*COMPOSE, 'up', '-d', '--build'], '컨테이너 기동', env=env)
    say('앱이 응답하기를 기다리는 중 (최대 120초)')
    deadline = time.monotonic() + 120
    while True:
        try:
            status, _ = call('GET', '/v1/payments/1')
            break
        except DemoFailure:
            if time.monotonic() > deadline:
                logs = run([*COMPOSE, 'logs', '--tail', '20', 'app'], '앱 로그 읽기')
                raise DemoFailure(f'앱이 120초 안에 응답하지 않습니다\n{logs}')
            time.sleep(1)
    check('인증 없는 결제 조회', 401, status)
    check('인증 없는 운영 API', 401, call('GET', '/v1/ops/recovery-tasks')[0])


def clean_up():
    """만든 것을 지운다. 실패하면 직접 지우는 방법을 알려 주고 False를 돌려준다."""
    for number in SIGNALS:
        signal.signal(number, signal.SIG_IGN)
    say('\n정리하는 중 (컨테이너, 볼륨, 이미지)')
    try:
        # 터미널의 Ctrl+C는 자식 프로세스에도 가므로, 지우는 명령은 따로 떼어 실행한다
        # 신호를 무시하는 동안 Docker가 멈추면 끝낼 방법이 없으므로 시간을 제한한다
        run([*COMPOSE, *DOWN], '정리', start_new_session=True, timeout=120)
    except DemoFailure as failure:
        say(f'{failure}\n직접 지우려면: {down_command()}')
        return False
    say('정리했습니다')
    return True


def explain_keep():
    say('\n띄운 컨테이너를 지우지 않습니다 (--keep)')
    say(f'  지우기       {down_command()}')
    say(f'  비밀값 보기  docker compose -p {PROJECT} exec app printenv PAYMENT_ONLINE_TOKEN')


def compose_path():
    return os.path.relpath(HERE / 'compose.yml')


def down_command():
    return f'docker compose -p {PROJECT} -f {compose_path()} {" ".join(DOWN)}'


def interrupt(signum, frame):
    # 정리 중에 다시 눌러도 끊기지 않게, 첫 신호 뒤의 신호는 무시한다
    for number in SIGNALS:
        signal.signal(number, signal.SIG_IGN)
    raise KeyboardInterrupt


def run(command, step, **options):
    """저장소 루트에서 명령을 실행한다. 성공하면 출력을 돌려주고, 실패하면 마지막 20줄을 보여 준다."""
    try:
        result = subprocess.run(command, cwd=REPO, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, errors='replace', **options)
    except subprocess.TimeoutExpired as expired:
        raise DemoFailure(f'{step} 실패 ({expired.timeout:.0f}초 안에 끝나지 않음)')
    if result.returncode:
        tail = '\n'.join(result.stdout.splitlines()[-20:])
        raise DemoFailure(f'{step} 실패 (종료 코드 {result.returncode})\n{tail}')
    return result.stdout


# ---- 세 장면 ----

def scenes(token):
    sql('INSERT INTO orders (order_ref, channel, member_id, amount, created_at) VALUES '
        f"('DEMO-1', 'ONLINE', {MEMBER_ID}, 30000, UTC_TIMESTAMP(6)), "
        f"('DEMO-2', 'ONLINE', {MEMBER_ID}, 80000, UTC_TIMESTAMP(6));")

    say('\n[1] 정상 결제')
    status, body = pay(token, 'demo-key-1', 'DEMO-1', 30000, 'mock-approve')
    check('장면 1 응답', (201, 'PAID'), (status, body.get('status')))
    row('POST /v1/payments', f'{status} {body["status"]}')
    check_counts(body['paymentId'], total=1)

    say('\n[2] 응답이 사라진 결제')
    # Mock은 승인을 저장한 뒤 4초 늦게 답하고, 앱은 2초에 끊는다
    lost_request = ('demo-key-2', 'DEMO-2', 80000, 'mock-delay-4000')
    sent = time.monotonic()
    status, body = pay(token, *lost_request)
    answered = time.monotonic()
    check('장면 2 첫 응답', (202, 'UNKNOWN'), (status, body.get('status')))
    payment_id = body['paymentId']
    row('POST /v1/payments', f'{status} {body["status"]}', f'({answered - sent:.1f}초, 앱은 결과를 모른다)')
    check('장면 2 확정 전의 결제사 승인', 1, approvals_of(payment_id))
    row('결제사 DB', '승인 1건', '(결제사는 이미 승인했다)')
    say('    ... 복구 작업이 결제사에 조회')
    while body.get('status') != 'PAID':
        if time.monotonic() - answered > 60:
            raise DemoFailure(f'검사 실패: 60초 안에 확정되지 않았습니다. 기대 PAID, 실제 {body.get("status")}')
        time.sleep(0.5)
        status, body = call('GET', f'/v1/payments/{payment_id}', token)
        check('장면 2 조회 응답', 200, status)
    row('GET /v1/payments/…', f'{status} {body["status"]}', f'({time.monotonic() - answered:.1f}초 뒤)')
    check_counts(payment_id, total=2)

    say('\n[3] 같은 요청 재전송')
    status, body = pay(token, *lost_request)
    check('장면 3 응답', (200, 'PAID'), (status, body.get('status')))
    check('장면 3의 paymentId', payment_id, body.get('paymentId'))
    row('POST /v1/payments', f'{status} {body["status"]}', '(같은 paymentId, 다시 승인하지 않는다)')
    check_counts(payment_id, total=2)


def check_counts(payment_id, total):
    """이 결제의 승인 시도·결제사 승인·승인 원장은 1건씩이고, 두 결제사 전체의 승인은 total건이어야 한다."""
    check('승인 시도 건수', 1, attempts_of(payment_id))
    check('결제사 승인 건수', 1, approvals_of(payment_id))
    check('승인 원장 건수', 1, entries_of(payment_id))
    check('두 결제사 전체의 승인 건수', total, total_approvals())
    say(f'    승인 시도 1건, 결제사 승인 1건, 승인 원장 1건 (결제사 전체 승인 {total}건)   확인')


def check(label, expected, actual):
    if expected != actual:
        raise DemoFailure(f'검사 실패: {label}: 기대 {expected}, 실제 {actual}')


# ---- HTTP ----

def pay(token, key, order_ref, amount, card_token):
    body = {'orderRef': order_ref, 'channel': 'ONLINE', 'legs': [{'method': 'CARD', 'amount': amount}],
            'authToken': card_token}
    return call('POST', '/v1/payments', token, body, {'Idempotency-Key': key})


def call(method, path, token=None, body=None, headers=None):
    """(상태 코드, JSON 본문). token이 없으면 인증 헤더 없이 보낸다."""
    headers = dict(headers or {}, **{'Content-Type': 'application/json'})
    if token:
        headers.update({'X-Client-Token': token, 'X-Member-Id': str(MEMBER_ID)})
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(BASE_URL + path, data=data, headers=headers, method=method)
    try:
        try:
            response = HTTP.open(request, timeout=10)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            return response.getcode(), json.loads(response.read() or '{}')
    except (OSError, ValueError, http.client.HTTPException) as error:
        raise DemoFailure(f'{method} {path} 요청 실패: {error}')


# ---- DB ----

def sql(text):
    """MySQL 컨테이너 안에서 SQL을 실행하고 출력을 돌려준다. 앱과 Mock의 DB를 함께 읽으므로 root로 접속한다."""
    command = [*COMPOSE, 'exec', '-T', '-e', 'MYSQL_PWD=root', 'mysql',
               'mysql', '-uroot', '-N', '-B', '--default-character-set=utf8mb4', 'payment_lab']
    result = subprocess.run(command, input=text, capture_output=True, text=True)
    if result.returncode:
        raise DemoFailure(f'SQL 실행 실패\n{result.stderr.strip()}')
    return result.stdout


def count(text):
    return int(sql(text))


def attempts_of(payment_id):
    return count('SELECT COUNT(*) FROM payment_attempt a JOIN payment_leg g ON g.id = a.leg_id '
                 f"WHERE g.payment_id = {int(payment_id)} AND a.operation = 'AUTHORIZE';")


def entries_of(payment_id):
    return count('SELECT COUNT(*) FROM payment_entry e JOIN payment_leg g ON g.id = e.leg_id '
                 f"WHERE g.payment_id = {int(payment_id)} AND e.action = 'AUTHORIZE';")


# 두 결제사(Mock)가 저장한 승인 전부
PROVIDER_APPROVALS = (
    "(SELECT 'A' AS provider, request_id FROM mockpg.mock_authorization WHERE status = 'APPROVED' "
    "UNION ALL SELECT 'B', request_id FROM mockpg_b.mock_authorization WHERE status = 'APPROVED') m")


def approvals_of(payment_id):
    # 요청 ID는 결제사 안에서만 유일하므로 결제사도 맞춘다
    return count(f'SELECT COUNT(*) FROM {PROVIDER_APPROVALS} '
                 'JOIN payment_attempt a ON m.provider = a.provider COLLATE utf8mb4_0900_bin '
                 'AND m.request_id = a.merchant_request_id '
                 'JOIN payment_leg g ON g.id = a.leg_id '
                 f"WHERE g.payment_id = {int(payment_id)} AND a.operation = 'AUTHORIZE';")


def total_approvals():
    return count(f'SELECT COUNT(*) FROM {PROVIDER_APPROVALS};')


# ---- 출력 ----

def say(text):
    try:
        print(text, flush=True)
    except OSError:
        pass  # 출력을 받던 쪽(tee, 닫힌 터미널)이 먼저 끝나도 정리는 해야 한다


def row(what, result, note=''):
    say(f'    {pad(what, 22)}{pad(result, 14)}{note}'.rstrip())


def pad(text, width):
    """한글은 터미널에서 두 칸이므로 화면 폭을 기준으로 채운다."""
    wide = sum(unicodedata.east_asian_width(char) in 'WF' for char in text)
    return text + ' ' * max(width - len(text) - wide, 1)


if __name__ == '__main__':
    sys.exit(main())
