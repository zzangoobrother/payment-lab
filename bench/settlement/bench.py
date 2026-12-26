#!/usr/bin/env python3
"""정산 배치 측정 도구(설계 6.1). 명령은 README.md를 본다."""
import argparse
import pathlib
import re
import signal
import sys

import compare
import environment
import seed
import stages

INPUTS = ('normal', 'two-day', 'mismatch')
KILL_ATTEMPTS = 5
# --label과 compare의 이름은 work/ 아래의 파일 이름이 된다
NAME = re.compile(r'[A-Za-z0-9_-]{1,64}')


def name(value):
    if not NAME.fullmatch(value):
        raise argparse.ArgumentTypeError(f'이름은 영문, 숫자, -, _ 1~64자입니다: {value!r}')
    return value


def parser():
    root = argparse.ArgumentParser(prog='bench.py', description='정산 배치 측정 도구')
    commands = root.add_subparsers(dest='command', required=True)
    commands.add_parser('up', help='paylab-bench를 띄운다')
    commands.add_parser('down', help='paylab-bench의 컨테이너와 볼륨을 지운다')

    def measured(command_name, help_text, with_input=True, label=True):
        command = commands.add_parser(command_name, help=help_text)
        if with_input:
            command.add_argument('input', choices=INPUTS)
        command.add_argument('--rows', type=int, required=True, help='카드 원장 수')
        command.add_argument('--jar', required=True)
        if label:
            command.add_argument('--label', type=name, required=True)
        return command

    measured('prepare', '입력을 만들어 덤프한다', label=False).add_argument(
        '--fast', action='store_true', help='normal의 ①을 SQL로 채운다')
    measured('replay', 'after 덤프에서 ②~⑥').add_argument('--lease', default='10m')
    measured('create-only', 'before 덤프에서 Mock을 멈추고 ①')
    measured('kill-test', '단계 도중 SIGKILL 뒤 재실행').add_argument(
        '--stage', type=int, choices=sorted(stages.KILL_STEPS), required=True)
    measured('issue-heavy', '이슈가 많은 대사(B-13)', with_input=False)

    comparison = commands.add_parser('compare', help='두 캡처를 비교한다')
    comparison.add_argument('left', type=name)
    comparison.add_argument('right', type=name)
    comparison.add_argument('--without-runs', action='store_true', help='실행 기록을 빼고 비교한다')
    return root


def check_rows(args):
    if getattr(args, 'input', None) == 'two-day' and args.rows != seed.TWO_DAY_ROWS:
        raise SystemExit(f'two-day 입력은 {seed.TWO_DAY_ROWS}건으로 고정입니다')
    if args.rows < 200 or args.rows % 200:
        raise SystemExit('--rows는 200의 배수여야 합니다')
    if getattr(args, 'fast', False) and args.input != 'normal':
        raise SystemExit('--fast는 normal만 됩니다')


def required_dump(args):
    """이 명령이 되돌리는 덤프 이름. 없으면 None이다."""
    if args.command == 'prepare':
        return f'normal-{args.rows}-after' if args.input == 'mismatch' else None
    if args.command == 'issue-heavy':
        return f'normal-{args.rows}-after'
    suffix = 'before' if args.command == 'create-only' else 'after'
    return f'{args.input}-{args.rows}-{suffix}'


def preflight(args):
    """측정을 시작조차 못 할 이유를 옛 파일을 지우기 전에 거른다."""
    if not pathlib.Path(args.jar).is_file():
        raise SystemExit(f'jar가 없습니다: {args.jar}')
    name_of_dump = required_dump(args)
    if name_of_dump:
        environment.dump_info(name_of_dump)
    # mismatch의 prepare는 앱을 띄우지 않는다
    if not (args.command == 'prepare' and args.input == 'mismatch'):
        environment.require_free_ports()
    environment.sql('SELECT 1', 'mysql')
    environment.require_free_disk()


# ---- 명령 ----

def outputs(args):
    """이 명령이 남기는 파일. prepare는 결과만, 나머지는 label의 캡처와 결과다."""
    if args.command == 'prepare':
        return [stages.RESULTS / 'prepare' / f'{args.input}-{args.rows}.json']
    return [directory / f'{args.label}.json' for directory in (compare.CAPTURES, stages.RESULTS)]


def discard(paths):
    """지난 측정의 것을 이번 것으로 읽지 않게 지운다."""
    for path in paths:
        path.unlink(missing_ok=True)


def measure_submit(provider, action, day):
    """결제사 하나의 ① 측정. 문장 수는 그 결제사의 청구할 원장 수로 나눈다."""
    return stages.measure(f'submit-{provider}', [action], stages.unclaimed_entries(provider), day)


def halted_submit(business_date, provider):
    """Mock이 멈춘 ① 호출. 502로 멈춰야 한다."""
    def action():
        code, body = stages.submit_job('SUBMIT_ACQUISITION', business_date, provider)
        if code != 502 or body.get('code') != 'SETTLEMENT_PROVIDER_UNRESPONSIVE':
            raise SystemExit(f'Mock이 멈췄으면 ①은 502로 멈춰야 합니다: HTTP {code} {body}')
        return body

    return action


def prepare(args, day):
    dump_name = f'{args.input}-{args.rows}'
    business_date = day.business_date
    meta = {'input': args.input, 'rows': args.rows, 'fast': args.fast}

    if args.input == 'mismatch':
        environment.discard_dump(f'{dump_name}-after')
        # ①을 SQL로 채운 덤프에서 만들면 그 사실을 이어받는다
        meta['fast'] = environment.restore(f'normal-{args.rows}-after')['fast']
        seed.break_provider_b(args.rows)
        environment.analyze()
        environment.dump(f'{dump_name}-after', day, **meta)
        return 0

    for suffix in ('before', 'after'):
        environment.discard_dump(f'{dump_name}-{suffix}')
    seed.reset()
    # 앱이 뜨면서 빈 payment_lab을 마이그레이션한다
    with environment.App(args.jar):
        if args.input == 'normal':
            seed.seed_normal(args.rows, business_date)
        else:
            previous = seed.previous(business_date)
            seed.seed_previous_day(previous)
            environment.analyze()
            stages.run_previous_day(previous)
            seed.seed_day(business_date)
        environment.analyze()
        environment.dump(f'{dump_name}-before', day, **meta)

        submitted = []
        if args.fast:
            seed.fill_submit(args.rows, business_date)
        else:
            env = environment.describe(args.jar)
            for provider in stages.PROVIDERS:
                result = measure_submit(provider, stages.job('SUBMIT_ACQUISITION', business_date, provider), day)
                counts = result['counts'][0]
                print(f'① {provider}: {counts}', flush=True)
                if counts.get('unknown'):
                    raise SystemExit('①에서 결과를 확정하지 못한 청구가 생겼습니다. prepare를 다시 하세요')
                submitted.append(result)
        environment.analyze()
        environment.dump(f'{dump_name}-after', day, **meta)
        if submitted:
            # label의 결과와 이름이 겹치지 않게 폴더를 나눈다
            stages.save_results(f'prepare/{dump_name}', submitted, input=args.input, rows=args.rows,
                                day=business_date, env=env)
    day.check()
    return 0


def replay(args, day):
    info = environment.restore(f'{args.input}-{args.rows}-after')
    with environment.App(args.jar, args.lease):
        env = environment.describe(args.jar)
        results = stages.replay(args.input, args.rows, day, info['day'])
    total = sum(r['sec'] for r in results)
    print(f'②~⑥ 합계 {total:.2f}s')
    code = report_audit(args)
    if code == 0:
        stages.save_results(args.label, results, input=args.input, rows=args.rows, day=info['day'],
                            fast=info['fast'], lease=args.lease, env=env)
        compare.save(args.label, input=args.input, rows=args.rows, day=info['day'], jar_sha256=env['jar_sha256'])
    return code


def report_audit(args):
    """normal과 mismatch는 검산하고 어긋나면 1이다."""
    if args.input == 'two-day':
        return 0
    failures = compare.audit(args.input, args.rows)
    for failure in failures:
        print('검산 실패: ' + failure)
    if not failures:
        print('검산 통과')
    return 1 if failures else 0


def create_only(args, day):
    info = environment.restore(f'{args.input}-{args.rows}-before')
    environment.compose('stop', 'mock-a', 'mock-b', capture=True)
    try:
        with environment.App(args.jar):
            env = environment.describe(args.jar)
            results = [measure_submit(provider, halted_submit(info['day'], provider), day)
                       for provider in stages.PROVIDERS]
    finally:
        environment.compose('start', 'mock-a', 'mock-b', capture=True)
        environment.wait_mocks()
    day.check()
    stages.save_results(args.label, results, input=args.input, rows=args.rows, day=info['day'], env=env)
    compare.save(args.label, input=args.input, rows=args.rows, day=info['day'], jar_sha256=env['jar_sha256'])
    return 0


def kill_test(args, day):
    # ⑥은 그룹 하나를 커밋한 뒤에 죽여야 하므로 마감 청크를 1로 준다
    extra = ['--settlement.close.chunk-size=1'] if args.stage == 6 else []
    for attempt in range(1, KILL_ATTEMPTS + 1):
        info = environment.restore(f'{args.input}-{args.rows}-after')
        try:
            stages.kill_test(args.input, args.rows, day, info['day'], args.stage,
                             lambda: environment.App(args.jar, '1m', extra))
            break
        except stages.MissedKill as missed:
            print(f'{missed} (시도 {attempt}/{KILL_ATTEMPTS})', flush=True)
            if attempt == KILL_ATTEMPTS:
                raise
    code = report_audit(args)
    if code == 0:
        compare.save(args.label, input=args.input, rows=args.rows, day=info['day'],
                     jar_sha256=environment.jar_sha256(args.jar))
    return code


def issue_heavy(args, day):
    results = []
    for scenario in (stages.issues_closed, stages.issues_missing):
        info = environment.restore(f'normal-{args.rows}-after')
        with environment.App(args.jar):
            env = environment.describe(args.jar)
            results += scenario(args.rows, day, info['day'])
    stages.save_results(args.label, results, rows=args.rows, day=info['day'], fast=info['fast'], env=env)
    return 0


MEASUREMENTS = {'prepare': prepare, 'replay': replay, 'create-only': create_only, 'kill-test': kill_test,
                'issue-heavy': issue_heavy}


def measurement(args):
    """성공한 측정만 캡처와 결과를 남긴다. 검사에서 거부한 명령은 아무 파일도 지우지 않는다."""
    check_rows(args)
    day = environment.Day()
    preflight(args)
    stale = outputs(args)
    discard(stale)
    succeeded = False
    try:
        with environment.CommitWatch():
            code = MEASUREMENTS[args.command](args, day)
        day.check()
        succeeded = code == 0
        return code
    finally:
        if not succeeded:
            discard(stale)


def main(argv=None):
    args = parser().parse_args(argv)
    # 비교는 파일만 읽으므로 측정 중에도 된다
    if args.command == 'compare':
        return compare.compare(args.left, args.right, args.without_runs)
    held = environment.lock()
    try:
        if args.command == 'up':
            environment.up()
            return 0
        if args.command == 'down':
            environment.down()
            return 0
        return measurement(args)
    finally:
        held.close()


def terminate(signum, frame):
    # finally가 돌아 띄운 앱을 내리게 한다
    raise SystemExit(128 + signum)


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGHUP, terminate)
    sys.exit(main())
