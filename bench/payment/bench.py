#!/usr/bin/env python3
"""결제 부하와 복구 시간 측정 도구(설계 6.1~6.3). 명령은 README.md를 본다."""
import argparse
import json
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

import audit
import cancel_kill
import channel
import environment
import faults
import measure
import order_outbox

# --label은 work/results/ 아래의 파일 이름이 된다
NAME = re.compile(r'[A-Za-z0-9_-]{1,64}')
RESULTS = environment.WORK / 'results'
# 장애를 풀거나 부하를 끊은 뒤 대상의 확정을 기다리는 상한
JUDGE_SECONDS = 600
# 도구가 SIGINT로 끊는 부하의 k6 지속 시간에 더하는 여유. 판정 상한보다 길어야 한다
LOAD_SLACK_SECONDS = JUDGE_SECONDS + 180
# 알림을 읽기 전에 마지막 수집과 평가(각 15초)를 기다리는 시간
ALERT_SETTLE_SECONDS = 30
# 프록시를 거치지 않는 측정. Prometheus 수집이 모자라면 측정 전체가 무효다
DIRECT = ('load', 'soak', 'channel')
# 정상 부하로 판정하는 측정. 알림이 켜지면 불합격이다
NORMAL = ('load', 'soak')


def name(value):
    if not NAME.fullmatch(value):
        raise argparse.ArgumentTypeError(f'이름은 영문, 숫자, -, _ 1~64자입니다: {value!r}')
    return value


def positive(value):
    number = int(value)
    if number <= 0:
        raise argparse.ArgumentTypeError(f'1 이상이어야 합니다: {value}')
    return number


def parser():
    root = argparse.ArgumentParser(prog='bench.py', description='결제 부하와 복구 시간 측정 도구')
    commands = root.add_subparsers(dest='command', required=True)
    commands.add_parser('up', help='paylab-payment를 띄운다')
    commands.add_parser('down', help='paylab-payment의 컨테이너와 볼륨을 지운다')
    commands.add_parser('audit', help='지금 DB에 검산만 한다')

    def measured(command_name, help_text):
        command = commands.add_parser(command_name, help=help_text)
        command.add_argument('--jar', required=True)
        command.add_argument('--label', type=name, required=True)
        return command

    load = measured('load', '프록시 없이 정상 부하')
    load.add_argument('--rps', type=int, choices=(10, 50, 100), required=True)
    load.add_argument('--warm', type=int, default=15)
    load.add_argument('--seconds', type=positive, default=120)
    measured('soak', '100 TPS 12분').set_defaults(rps=100, warm=15, seconds=720)
    recover = measured('recover', '20 TPS 도중의 장애와 복구')
    recover.add_argument('--fault', choices=('lost', 'paused'), required=True)
    recover.add_argument('--seconds', type=positive, required=True, help='장애 시간')
    recover.add_argument('--quiet', action='store_true', help='장애를 풀기 직전에 부하를 끊는다')
    measured('single', '장애 중의 결제 한 건').add_argument('--seconds', type=positive, required=True)
    measured('restart', '100 TPS 도중에 앱을 SIGKILL하고 다시 띄운다')
    measured('backlog', '밀린 미확정을 넣고 앱을 띄운다').add_argument('--rows', type=positive, required=True)
    measured('slow', 'A 요청의 20%%만 3초 늦추고 100 TPS 60초')
    mixed = measured('channel', '온라인과 매장을 섞은 부하')
    mixed.add_argument('--online', type=int, choices=(50, 100, 150, 200, 300, 400, 500), required=True)
    mixed.add_argument('--pos', type=int, choices=(0, 5), required=True)
    mixed.add_argument('--reserved', type=int, choices=(0, 4), required=True)
    mixed.add_argument('--delay', type=int, choices=(100, 300), default=100, help='결제사 응답 지연(ms)')
    mixed.add_argument('--warm', type=int, default=15)
    mixed.add_argument('--seconds', type=positive, default=120)
    measured('cancel-kill', '부분 취소 도중 앱을 SIGKILL하고 다시 띄운다')
    order_outbox.add_commands(measured, positive)
    return root


def parse(argv):
    root = parser()
    args = root.parse_args(argv)
    if args.command == 'order-outage' and args.kill_at + args.down >= args.seconds:
        root.error(f'중단이 부하 안에 끝나야 합니다: --kill-at {args.kill_at} + --down {args.down} >= {args.seconds}')
    if args.command == 'channel':
        if args.warm < 0:
            root.error(f'--warm은 0 이상이어야 합니다: {args.warm}')
        # 예열과 본 구간은 시작 번호가 달라 각각 이 건수까지 주문이 있다. k6는 도착률 × 길이보다 한 건 더 보낼 수 있다
        longest = max(args.warm, args.seconds)
        for rate, limit, label in ((args.online, environment.ORDERS // 2, '온라인'),
                                   (args.pos, environment.POS_ORDERS // 2, '매장')):
            if rate * longest >= limit:
                root.error(f'{label} 요청 {rate * longest}건이 미리 넣는 주문 {limit}건과 같거나 넘습니다')
    return args


# ---- 명령 ----
# 각 함수는 앱이 떠 있고 주문이 들어 있는 상태에서 측정하고 (결과, 판정, 기한을 볼 시도 ID 또는 None)을 돌려준다.
# 남은 복구를 기다리는 것과 검산은 measurement()가 한다.

def steady(args, app, proxy):
    with environment.Load(args.label, args.rps, args.seconds, args.warm) as load:
        load.wait(args.warm + args.seconds + 120)
    summary = load.result()
    verdict = measure.load_verdict(summary['dropped'], summary['responses'], summary['p95'])
    reject(verdict, measure.load_problem(summary) or measure.unfinished_problem(summary))
    return {'load': summary}, verdict, None


def reject(verdict, reason):
    """reason이 있으면 그 까닭으로 측정을 무효로 한다."""
    if reason:
        verdict.update(valid=False, passed=False, invalid_reason=reason)


def require_dropped(verdict, extra, proxy):
    """응답 유실이 실제로 걸렸는지 본다. 프록시가 버린 요청이 없으면 장애 없이 잰 것이다."""
    extra['proxy_drop_requests'] = proxy.stats()['drop']['requests']
    if not extra['proxy_drop_requests']:
        reject(verdict, '프록시가 응답을 버린 요청이 없어 장애가 걸리지 않았습니다')


def judged(ids, released, deadline, found=None, **rule):
    """대상이 확정되거나 deadline이 될 때까지 기다려 판정을 고정한다.
    found는 확정 시각을 따로 써야 하는 호출자가 이미 읽은 wait_resolved의 결과다."""
    if found is None:
        found = faults.wait_resolved(ids, deadline)
    records = faults.records(ids)
    not_sent = {i for i in ids if measure.never_sent(found[i][2], found[i][3])}
    verdict = measure.judge(released, [(i, found[i][1]) for i in ids], records, not_sent=not_sent, **rule)
    verdict['frozen_at'] = time.time()
    verdict['record_statuses'] = {}
    for i in ids:
        status = '보내지 않음' if i in not_sent else records.get(i, ('기록 없음',))[0]
        verdict['record_statuses'][status] = verdict['record_statuses'].get(status, 0) + 1
    return verdict


def check_window(ids, verdict):
    """결과가 없는 대상이 기한 뒤 미처리로 끝났는지 본다. 남은 복구가 끝난 뒤에 부른다.
    판정 때 고정한 값은 고치지 않고, 여기서 본 값은 *_after_drain으로 남긴다. 기한 위반이면 불합격이다."""
    records = faults.records(ids)
    found = faults.states(ids)
    not_sent = {i for i in ids if measure.never_sent(found[i][2], found[i][3])}
    rows = [(i, found[i][0], found[i][1], found[i][2], found[i][3]) for i in ids
            if i not in not_sent and records.get(i, (None,))[0] not in ('APPROVED', 'DECLINED')]
    verdict['not_sent_after_drain'] = len(not_sent)
    violations = measure.window_violations(rows)
    verdict['without_result_seconds_after_drain'] = [None if done is None else round(done - created, 3)
                                         for _, created, done, _, _ in rows]
    verdict['window_violations'] = violations
    if violations:
        verdict['passed'] = False


def stop_load(load):
    load.stop()
    return load.result()


def recover(args, app, proxy):
    extra = {}
    with environment.Load(args.label, 20, 20 + args.seconds + LOAD_SLACK_SECONDS) as load:
        time.sleep(20)
        with faults.fault(args.fault, proxy) as release:
            extra['fault_started'] = time.time()
            time.sleep(args.seconds)
            if args.quiet:
                load.stop()
            released, took = release()
        extra.update(released=released, release_command_seconds=took)
        time.sleep(faults.PICK_DELAY)
        faults.wait_older_transactions(released)
        ids = faults.pick(released)
        verdict = judged(ids, released, released + JUDGE_SECONDS, minimum=20)
        if faults.pick(released) != ids:
            verdict.update(valid=False, passed=False, invalid_reason='대상 ID 집합이 달라졌습니다')
        extra['load'] = stop_load(load)
    reject(verdict, measure.load_problem(extra['load']))
    if args.fault == 'lost':
        require_dropped(verdict, extra, proxy)
    return extra, verdict, ids


def pay(order):
    """결제 한 건. (응답 코드, 결제 상태)를 돌려준다."""
    body = {'orderRef': f'B-{order}', 'channel': 'ONLINE', 'legs': [{'method': 'CARD', 'amount': 10000}],
            'authToken': 'mock-delay-100'}
    request = urllib.request.Request(environment.APP_URL + '/v1/payments', data=json.dumps(body).encode(), headers={
        'Content-Type': 'application/json', 'X-Client-Token': 'bench-on', 'X-Member-Id': '1',
        'Idempotency-Key': str(uuid.uuid4())})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, json.load(response).get('status')
    except urllib.error.HTTPError as error:
        return error.code, None


def single(args, app, proxy):
    extra = {}
    with faults.fault('lost', proxy) as release:
        extra['fault_started'] = time.time()
        extra['response'] = pay(environment.ORDERS - 1)
        time.sleep(args.seconds)
        released, took = release()
    extra.update(released=released, release_command_seconds=took)
    time.sleep(faults.PICK_DELAY)
    faults.wait_older_transactions(released)
    ids = faults.pick(released)
    verdict = judged(ids, released, released + JUDGE_SECONDS, exactly=1)
    if faults.pick(released) != ids:
        verdict.update(valid=False, passed=False, invalid_reason='대상 ID 집합이 달라졌습니다')
    require_dropped(verdict, extra, proxy)
    return extra, verdict, ids


def restart(args, app, proxy):
    extra = {}
    with environment.Load(args.label, 100, LOAD_SLACK_SECONDS) as load:
        time.sleep(10)
        app.kill()
        extra['killed_at'] = time.time()
        ids = [int(row[0]) for row in environment.sql(
            "SELECT id FROM payment_attempt WHERE status = 'SENDING' AND operation = 'AUTHORIZE' ORDER BY id")]
        ready = app.start()
        extra['ready_at'] = ready
        extra['app_down'] = [extra['killed_at'], ready]
        found = faults.wait_resolved(ids, ready + JUDGE_SECONDS)
        verdict = measure.restart_verdict(len(ids), sum(found[i][1] is None for i in ids))
        verdict['seconds'] = sorted(round(found[i][1] - ready, 3) for i in ids if found[i][1] is not None)
        extra['load'] = stop_load(load)
    reject(verdict, measure.load_problem(extra['load']))
    return extra, verdict, ids


def insert_backlog(rows):
    """5분 간격으로 밀린 미확정 승인을 SQL로 만든다. Mock A에는 같은 요청 ID의 승인이 있다."""
    created = 'UTC_TIMESTAMP(6) - INTERVAL 2 MINUTE'
    updated = 'UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE'
    number = f'WITH RECURSIVE s(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM s WHERE n < {rows}) SELECT n'
    # 다음 실행 시각은 앞으로 1~5분에 고르게 둔다
    next_run = f'UTC_TIMESTAMP(6) + INTERVAL (60000000 + (b.n - 1) * {240000000 // rows}) MICROSECOND'
    environment.sql(
        f'SET SESSION cte_max_recursion_depth = {rows + 1};'
        f'CREATE TEMPORARY TABLE b (n BIGINT PRIMARY KEY, request_id CHAR(36), ext_tx_id CHAR(38)) '
        f"COLLATE utf8mb4_0900_bin;"
        f"INSERT INTO b {number}, UUID(), CONCAT('A-', UUID()) FROM s;"
        'INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version, created_at, '
        f"updated_at, card_group) SELECT n, CONCAT('R-', n), 'ONLINE', 1, 10000, 'KRW', 'UNKNOWN', 0, {created}, "
        f"{updated}, 'GENERAL' FROM b;"
        'INSERT INTO orders (order_ref, channel, member_id, amount, active_payment_id, created_at) '
        f"SELECT CONCAT('R-', n), 'ONLINE', 1, 10000, n, {created} FROM b;"
        'INSERT INTO payment_leg (id, payment_id, method, amount, status, active_attempt_id, version) '
        "SELECT n, n, 'CARD', 10000, 'UNKNOWN', n, 0 FROM b;"
        'INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider, merchant_request_id, amount, '
        'status, next_check_at, version, created_at, updated_at, gateway_contract, route_policy_version) '
        f"SELECT n, n, 'AUTHORIZE', 1, 'A', request_id, 10000, 'UNKNOWN', {next_run}, 0, {created}, {updated}, "
        "'WINDOWED', '2026-12-20.1' FROM b;"
        'INSERT INTO recovery_task (attempt_id, task_type, state, retry_count, next_run_at, last_outcome, version, '
        f"created_at, updated_at) SELECT n, 'INQUIRE_AUTHORIZATION', 'PENDING', 3, {next_run}, 'NO_RESPONSE', 0, "
        f'{created}, {updated} FROM b;'
        'INSERT INTO mockpg.mock_authorization (request_id, status, amount, ext_tx_id, requested_at, created_at) '
        f"SELECT request_id, 'APPROVED', 10000, ext_tx_id, {created}, {created} FROM b;")


def backlog(args, app, proxy):
    stopped = time.time()
    app.stop()
    insert_backlog(args.rows)
    ready = app.start()
    ids = list(range(1, args.rows + 1))
    deadline = ready + JUDGE_SECONDS
    # 판정과 앞당긴 뒤의 시간이 같은 확정 시각(상한까지)을 쓴다
    found = faults.wait_resolved(ids, deadline)
    judged_verdict = judged(ids, ready, deadline, found=found, exactly=args.rows)
    pulled = measure.pulled_at(app.log.read_text(errors='replace'))
    verdict = measure.backlog_verdict(judged_verdict, ready, pulled, [found[i][1] for i in ids])
    return {'ready_at': ready, 'pulled_at': pulled, 'app_down': [stopped, ready]}, verdict, None


def slow(args, app, proxy):
    extra = {}
    proxy.mode('slow')
    with environment.Load(args.label, 100, 60) as load:
        # 새 요청은 60초에 끊기고, 이미 보낸 요청의 응답까지 받고 끝난다
        load.wait(180)
    cut = time.time()
    stats = proxy.stats()['slow']
    proxy.mode('pass')
    summary = load.result()
    payments = load.unknown_payments()
    ids = faults.attempts_of_payments(payments)
    # 시작 시각은 결제사가 기록한 때다(해제 시각 0은 언제나 기록 시각보다 이르다)
    verdict = judged(ids, 0.0, cut + JUDGE_SECONDS, minimum=20, count_only_below_minimum=True)
    # P-1은 시간 기준이 없다(비율은 기록만 한다). 측정이 유효하고 기한 위반이 없으면 합격이다
    verdict['passed'] = verdict['valid']
    # 부하를 끊지 않고 끝까지 기다렸으므로 끝나지 않은 요청이 있으면 안 된다
    reject(verdict, measure.load_problem(summary) or measure.unfinished_problem(summary))
    if not stats['delayed']:
        reject(verdict, '프록시가 늦춘 요청이 없어 장애가 걸리지 않았습니다')
    extra.update(load=summary, load_cut_at=cut, unknown_payments=len(payments),
                 proxy={**stats, 'delayed_ratio': stats['delayed'] / stats['requests'] if stats['requests'] else None})
    return extra, verdict, ids


MEASUREMENTS = {'load': steady, 'soak': steady, 'recover': recover, 'single': single, 'restart': restart,
                'backlog': backlog, 'slow': slow, 'channel': channel.run}


def collect_alerts(start, end, down):
    """알림 기록. 읽지 못했거나 수집이 모자라면 valid가 False라 '알림 없음'과 구분된다."""
    try:
        coverage = measure.scrape_coverage(
            measure.up_samples(environment.PROMETHEUS_URL, start, end), start, end, down)
        return {**coverage, **measure.alerts(environment.PROMETHEUS_URL, start, end)}
    except OSError as error:
        return {'valid': False, 'reason': f'Prometheus를 읽지 못했습니다: {type(error).__name__}',
                'up_samples': None, 'up_expected': None, 'alerts': None, 'maxima': None}


def measurement(args):
    if not pathlib.Path(args.jar).is_file():
        raise SystemExit(f'jar가 없습니다: {args.jar}')
    environment.require_k6()
    environment.require_free_ports()
    environment.require_free_disk()
    environment.require_mocks()
    skew = environment.clock_skew()
    environment.require_clock_skew(skew)

    result_file = RESULTS / f'{args.label}.json'
    # 지난 측정의 것을 이번 것으로 읽지 않게 지운다
    result_file.unlink(missing_ok=True)
    app_log = environment.WORK / f'{args.label}.app.log'
    app_log.unlink(missing_ok=True)
    environment.WORK.mkdir(parents=True, exist_ok=True)
    if shutil.which('caffeinate'):
        subprocess.Popen(['caffeinate', '-i', '-w', str(os.getpid())])

    environment.reset_databases()
    a_url = environment.MOCK_URL['A'] if args.command in DIRECT else environment.PROXY_URL
    proxy = None if args.command in DIRECT else faults.Proxy(
        environment.PROXY_PORT, environment.MOCK_URL['A'], log=environment.WORK / f'{args.label}.proxy.log')
    try:
        if proxy:
            proxy.__enter__()
        options = [f'{channel.RESERVED_OPTION}{args.reserved}'] if args.command == 'channel' else []
        with environment.App(args.jar, app_log, a_url, options) as app:
            app.start()
            environment.fresh_prometheus()
            environment.wait_scraped()
            environment.seed_orders()
            if args.command == 'channel':
                environment.seed_pos_orders()
            described = environment.describe(args.jar)
            payments = int(environment.scalar('SELECT COUNT(*) FROM payment'))
            started = time.time()
            with faults.OverdueSampler() as sampler:
                extra, verdict, window_ids = MEASUREMENTS[args.command](args, app, proxy)
                # 어느 명령이든 남은 복구가 끝난 뒤에 검산한다. 판정값은 앞에서 고정한 것을 그대로 쓴다.
                # 판정 뒤에 남은 적체도 봐야 하므로 표본기가 도는 동안 기다린다
                drained = faults.drain()
            if window_ids is not None:
                check_window(window_ids, verdict)
            checked = audit.run()
            time.sleep(ALERT_SETTLE_SECONDS)
            alerts = collect_alerts(started, time.time(), extra.get('app_down'))
    finally:
        if proxy and proxy.process:
            proxy.__exit__(None, None, None)

    end_skew = environment.clock_skew()
    if abs(end_skew) > environment.MAX_SKEW_SECONDS:
        verdict.update(valid=False, passed=False, invalid_reason='시계 차이가 1초를 넘었습니다')
    # 프록시를 거치지 않는 측정은 수집이 모자라 앱의 상태를 알 수 없으면 측정 전체가 무효다
    if args.command in DIRECT and not alerts['valid']:
        reject(verdict, alerts['reason'])
    # channel의 verdict.valid는 설계의 '유효'라 검산과 남은 복구까지 담는다
    if args.command == 'channel' and verdict['valid'] and not (checked['passed'] and drained):
        reject(verdict, '검산에 실패했습니다' if not checked['passed'] else '남은 복구가 끝나지 않았습니다')
    # 정상 부하는 알림이 하나라도 켜지면 불합격이다. 장애 측정과 과부하 측정(channel)은 알림이 켜질 수 있다
    firing = measure.firing_alerts(alerts['alerts']) if args.command in NORMAL else []
    if firing:
        verdict.update(passed=False, firing_alerts=firing,
                       failed_reason=f'정상 부하에서 알림이 켜졌습니다: {", ".join(firing)}')
    passed = measure.final_passed(verdict, checked, drained)
    result = {'passed': passed, 'command': args.command, 'args': vars(args), 'started_at': started, 'finished_at': time.time(),
              'environment': described, 'payment_rows_at_start': payments,
              'clock_skew_seconds': [skew, end_skew], 'verdict': verdict, 'audit': checked, 'drained': drained, **extra,
              'recovery_backlog': sampler.result(),
              'circuit_transitions': measure.circuit_transitions(app_log.read_text(errors='replace')),
              'alerts': alerts}
    if args.command == 'channel':
        result['delay_ms'] = args.delay
    RESULTS.mkdir(parents=True, exist_ok=True)
    result_file.write_text(json.dumps(result, ensure_ascii=False, indent=2))
    summarize(result, result_file)
    return 0 if passed else 1


def summarize(result, result_file):
    alerts = result['alerts']
    print(f'합격: {result["passed"]} (남은 복구 완료 {result["drained"]}, 알림 기록 유효 {alerts["valid"]}, '
          f'up 표본 {alerts["up_samples"]}/{alerts["up_expected"]})')
    shown = {key: value for key, value in result['verdict'].items() if key not in ('seconds', 'rule')}
    print(f'판정: {json.dumps(shown, ensure_ascii=False)}')
    if 'load' in result:
        print(f'부하: {json.dumps(result["load"], ensure_ascii=False)}')
    audit.report(result['audit'])
    print(f'결과: {result_file}')


def main(argv=None):
    args = parse(argv)
    held = environment.lock()
    try:
        if args.command == 'up':
            environment.up()
            return 0
        if args.command == 'down':
            environment.down()
            return 0
        if args.command == 'audit':
            result = audit.run()
            audit.report(result)
            return 0 if result['passed'] else 1
        if args.command == 'cancel-kill':
            # 주문, 장애 주입, 검산이 다른 측정과 달라 measurement()를 쓰지 않는다
            return cancel_kill.run(args)
        if args.command in order_outbox.COMMANDS:
            return order_outbox.COMMANDS[args.command](args)
        return measurement(args)
    finally:
        held.close()


def terminate(signum, frame):
    # finally가 돌아 띄운 프로세스를 내리고 장애를 풀게 한다
    raise SystemExit(128 + signum)


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGHUP, terminate)
    sys.exit(main())
