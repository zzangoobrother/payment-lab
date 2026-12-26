"""운영 API 호출, 단계별 측정, 입력별 시나리오, 강제 종료(B-6), 이슈가 많은 대사(B-13)."""
import json
import subprocess
import threading
import time
import urllib.error
import urllib.request

import environment
import seed

RESULTS = environment.WORK / 'results'
OPS_URL = f'http://127.0.0.1:{environment.APP_PORT}/v1/ops/settlement'
PROVIDERS = ('A', 'B')
SAMPLE_SECONDS = 0.5
# 4천 건 이하의 replay는 ⑤를 두 번 돌린다(B-4)
TWICE_UP_TO = 4000
KILL_STEPS = {4: 'import-acq', 5: 'reconcile-1', 6: 'close'}
KILL_JOBS = {4: 'IMPORT_ACQUISITIONS', 5: 'RECONCILE', 6: 'CLOSE_SETTLEMENT'}
CLOSED_ISSUES = 10_000


# ---- HTTP ----

def _post(path, body, content_type):
    request = urllib.request.Request(OPS_URL + path, body, {
        'Content-Type': content_type, 'X-Ops-Token': 'bench', 'X-Operator-Id': 'bench'})
    try:
        with urllib.request.urlopen(request, timeout=7200) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.loads(error.read() or b'{}')


def post(path, body):
    return _post(path, json.dumps(body).encode(), 'application/json')


def submit_job(job_type, day, provider=None):
    body = {'jobType': job_type, 'businessDate': day, 'reason': 'bench'}
    if provider:
        body['provider'] = provider
    return post('/jobs', body)


def succeeded(what, response):
    code, body = response
    if code != 200 or body.get('status') != 'SUCCEEDED':
        raise SystemExit(f'{what} 실패: HTTP {code} {body}')
    return body


def job(job_type, day, provider=None):
    """성공해야 하는 작업 하나."""
    return lambda: succeeded(f'{job_type} {provider or ""} {day}', submit_job(job_type, day, provider))


def jobs(job_type, day):
    return [job(job_type, day, provider) for provider in PROVIDERS]


def download(provider, kind, day):
    url = f'{environment.MOCK_URL[provider]}/v1/settlement-files/{kind}?businessDate={day}'
    with urllib.request.urlopen(url, timeout=300) as response:
        return response.read()


def upload(source_type, provider, day, change):
    """결제사 파일을 받아 change로 고쳐 업로드한다."""
    def action():
        content = change(download(provider, source_type.lower(), day))
        path = f'/source-files?type={source_type}&source={provider}&businessDate={day}&reason=bench'
        return succeeded(f'업로드 {source_type} {provider} {day}', _post(path, content, 'text/csv'))

    return action


# ---- 측정 ----

def lease_gap(observed, changes):
    """lease가 연장되지 않은 가장 긴 구간. 늦게 본 만큼을 더하려고 가장 긴 관측 간격을 더한다."""
    def longest(times):
        return max((b - a for a, b in zip(times, times[1:])), default=0)

    return longest(sorted(changes)) + longest(sorted(observed))


class Session:
    """한 줄짜리 조회를 거듭하는 MySQL 연결. docker exec를 매번 띄우지 않는다."""

    def __init__(self):
        self.process = subprocess.Popen(environment.mysql_client('-n', 'payment_lab'), stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, text=True)

    def row(self, query):
        self.process.stdin.write(query + ';\n')
        self.process.stdin.flush()
        line = self.process.stdout.readline()
        if not line:
            raise SystemExit(f'조회 연결이 끊겼습니다: {query}')
        return line.rstrip('\n').split('\t')

    def close(self):
        self.process.stdin.close()
        self.process.wait()


class Sampler(threading.Thread):
    """실행 중인 행의 lease_until, PREPARED 회차, 요약의 청구 생성 건수를 0.5초마다 본다."""

    QUERY = ("SELECT IFNULL((SELECT MAX(lease_until) FROM settlement_job_run WHERE status = 'RUNNING'), '-'), "
             "(SELECT COUNT(*) FROM settlement_run WHERE status = 'PREPARED'), "
             "(SELECT COUNT(*) FROM settlement_job_run WHERE status = 'RUNNING' AND (summary LIKE '%\"created\"%' "
             "OR summary LIKE '%\"netted\"%' OR summary LIKE '%\"deferred\"%'))")

    def __init__(self):
        super().__init__(daemon=True)
        self.session = Session()
        self.samples = []
        self.stopped = threading.Event()

    def run(self):
        while not self.stopped.is_set():
            started = time.monotonic()
            lease, prepared, created = self.session.row(self.QUERY)
            self.samples.append((time.monotonic(), lease, int(prepared), int(created)))
            self.stopped.wait(max(0, SAMPLE_SECONDS - (time.monotonic() - started)))

    def finish(self, start, end):
        """작업의 시작과 끝도 lease가 바뀐 시각으로 친다."""
        self.stopped.set()
        self.join()
        self.session.close()
        samples = [sample for sample in self.samples if start <= sample[0] <= end]
        changes, previous = [start, end], None
        for at, lease, _, _ in samples:
            if lease == '-':
                continue
            if previous is not None and lease != previous:
                changes.append(at)
            previous = lease
        observed = [start] + [sample[0] for sample in samples] + [end]
        observation = lease_gap(observed, [])
        prepared = next((at for at, _, count, _ in samples if count), None)
        # 생성 건수는 청구 생성 트랜잭션이 커밋해야 보인다(실행 시작 -> 생성 커밋).
        # lease 변경으로 보면 생성이 첫 표본 전에 끝났을 때 전송의 갱신을 생성으로 읽는다
        created = next((at for at, _, _, count in samples if count), None)
        return {'lease_gap': lease_gap(observed, changes), 'observation_gap': observation,
                'create_sec': None if created is None else created - start + observation,
                'ready_sec': None if prepared is None else prepared - start + observation}


def statement_count():
    """앱 계정이 보낸 SQL 문장 수. Mock은 root라 섞이지 않는다."""
    return int(environment.scalar(
        'SELECT COALESCE(SUM(COUNT_STAR), 0) FROM performance_schema.events_statements_summary_by_user_by_event_name '
        "WHERE USER = 'paymentlab' AND EVENT_NAME LIKE 'statement/sql/%'", 'performance_schema'))


def unclaimed_entries(provider):
    """그 결제사의 아직 청구가 없는 카드 원장 수. ①이 청구를 만들 대상이다."""
    return int(environment.scalar(
        'SELECT COUNT(*) FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id '
        'LEFT JOIN acquisition_request r ON r.payment_entry_id = e.id '
        f"WHERE a.provider = '{provider}' AND r.id IS NULL"))


def measure(name, actions, row_count, day):
    """단계 하나를 실행하고 시간, SQL 문장 수, 요약의 건수, lease 간격을 남긴다."""
    day.check()
    before = statement_count()
    seconds, counts, samples = 0.0, [], []
    for action in actions:
        sampler = Sampler()
        sampler.start()
        start = time.monotonic()
        response = action()
        end = time.monotonic()
        samples.append(sampler.finish(start, end))
        seconds += end - start
        counts.append(response.get('counts'))
    statements = statement_count() - before
    ready = [s['ready_sec'] for s in samples if s['ready_sec'] is not None]
    created = [s['create_sec'] for s in samples if s['create_sec'] is not None]
    result = {
        'stage': name, 'sec': round(seconds, 2), 'sql': statements,
        'sql_per_row': round(statements / row_count, 2),
        'lease_gap': round(max(s['lease_gap'] for s in samples), 2),
        'observation_gap': round(max(s['observation_gap'] for s in samples), 2),
        'ready_sec': round(max(ready), 2) if ready and name.startswith('close') else None,
        'create_sec': round(max(created), 2) if created and name.startswith('submit') else None,
        'counts': counts,
    }
    print(f"{name:<22}{seconds:9.2f}s  SQL {statements:>8} ({result['sql_per_row']}/행)  "
          f"lease 간격 {result['lease_gap']}s"
          + (f"  준비 {result['ready_sec']}s" if result['ready_sec'] is not None else '')
          + (f"  생성 {result['create_sec']}s" if result['create_sec'] is not None else ''), flush=True)
    day.check()
    return result


def save_results(label, stages, **meta):
    path = RESULTS / f'{label}.json'
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps({'label': label, **meta, 'stages': stages}, ensure_ascii=False, indent=1))


# ---- 시나리오 ----

def replay_steps(input_name, row_count, day):
    """after 덤프에서 끝까지 가는 (단계 이름, 호출 목록)."""
    reconcile = [job('RECONCILE', day)]
    close = ('close', [job('CLOSE_SETTLEMENT', day)])
    if input_name == 'two-day':
        return [
            ('upload-partial', [upload('TRANSACTIONS', 'A', day, seed.without_some_transactions)]),
            ('import-tx-B', [job('IMPORT_TRANSACTIONS', day, 'B')]),
            ('import-payout', jobs('IMPORT_PAYOUTS', day)),
            ('import-acq', jobs('IMPORT_ACQUISITIONS', day)),
            ('reconcile-1', reconcile),
            ('import-tx-A', [job('IMPORT_TRANSACTIONS', day, 'A')]),
            ('reconcile-2', reconcile),
            ('close-previous', [job('CLOSE_SETTLEMENT', seed.previous(day))]),
            close,
        ]
    steps = [('import-tx', jobs('IMPORT_TRANSACTIONS', day)),
             ('import-payout', jobs('IMPORT_PAYOUTS', day)),
             ('import-acq', jobs('IMPORT_ACQUISITIONS', day))]
    if input_name == 'mismatch':
        duplicate = upload('ACQUISITIONS', 'B', day,
                           lambda content: seed.with_duplicate_acquisitions(content, row_count))
        steps.append(('upload-dup', [duplicate]))
    steps.append(('reconcile-1', reconcile))
    if row_count <= TWICE_UP_TO:
        steps.append(('reconcile-2', reconcile))
    return steps + [close]


def expect(what, query, expected):
    actual = [tuple(row) for row in environment.sql(query)]
    if actual != expected:
        raise SystemExit(f'시나리오가 기대와 다릅니다({what}): 기대 {expected}, 실제 {actual}')


def check_two_day_step(name, day):
    """이틀 입력의 단계가 뜻한 상태를 만들었는지 본다."""
    missing = ("SELECT COUNT(*) FROM reconciliation_issue WHERE issue_type = 'EXTERNAL_MISSING' "
               "AND status IN ('WAITING', 'OPEN')")
    if name == 'reconcile-1':
        expect('첫 대사의 EXTERNAL_MISSING', missing, [(str(seed.PARTIAL_MISSING),)])
    elif name == 'reconcile-2':
        expect('둘째 대사의 EXTERNAL_MISSING', missing, [('0',)])
    elif name == 'close-previous':
        expect('D-1의 둘째 회차',
               "SELECT t.kind, IFNULL(t.provider, '-'), t.disposition, t.closed_issue_count "
               'FROM settlement_run_target t JOIN settlement_run r ON r.id = t.run_id '
               f"WHERE r.business_date = '{seed.previous(day)}' AND r.revision = 2 AND r.status = 'CLOSED' "
               'ORDER BY t.kind DESC',
               [('GROUP', 'B', 'INCLUDED', '1'), ('ADJUSTMENT', '-', 'INCLUDED', '0')])


def run_previous_day(day):
    """이틀 입력의 D-1을 마감하고 상충을 수동 종결한 뒤 A에 조정 하나를 기록한다(before의 앞부분)."""
    def run(actions):
        for action in actions:
            action()

    run(jobs('IMPORT_TRANSACTIONS', day))
    run([upload('TRANSACTIONS', 'B', day, seed.with_shifted_time)])
    run(jobs('IMPORT_PAYOUTS', day) + jobs('IMPORT_ACQUISITIONS', day))
    run([job('RECONCILE', day), job('CLOSE_SETTLEMENT', day)])
    expect('D-1 마감의 대상',
           "SELECT provider, disposition, IFNULL(exclusion_reason, '-') FROM settlement_run_target ORDER BY provider",
           [('A', 'INCLUDED', '-'), ('B', 'EXCLUDED', 'OPEN_ISSUE')])

    conflicts = environment.sql(
        "SELECT id FROM reconciliation_issue WHERE issue_type = 'SOURCE_CONFLICT' AND status = 'OPEN'")
    if len(conflicts) != 1:
        raise SystemExit(f'SOURCE_CONFLICT가 하나여야 합니다: {conflicts}')
    code, body = post(f'/issues/{conflicts[0][0]}/close', {'reason': 'bench'})
    if code != 200:
        raise SystemExit(f'수동 종결 실패: HTTP {code} {body}')

    group = environment.scalar("SELECT payout_group_id FROM settlement_item WHERE kind = 'GROUP' AND provider = 'A'")
    code, body = post('/adjustments', {'adjustmentRef': 'bench-adjustment-1', 'provider': 'A',
                                       'payoutGroupId': group, 'amount': -100, 'reason': 'bench'})
    if code not in (200, 201):
        raise SystemExit(f'조정 기록 실패: HTTP {code} {body}')


def replay(input_name, row_count, day, business_date):
    results = []
    for name, actions in replay_steps(input_name, row_count, business_date):
        results.append(measure(name, actions, row_count, day))
        if input_name == 'two-day':
            check_two_day_step(name, business_date)
    return results


# ---- 강제 종료 ----

class MissedKill(SystemExit):
    """죽이려던 순간을 놓쳤다. 덤프를 되돌려 다시 하면 된다."""


def confirm_killed_midway(stage):
    """죽인 직후(다시 띄우기 전)에 정말 단계 도중이었는지 보고 죽은 실행의 ID를 돌려준다."""
    def missed(found):
        return MissedKill(f'{KILL_STEPS[stage]}의 종료 시점을 놓쳤습니다: {found}')

    running = environment.sql("SELECT id, job_type FROM settlement_job_run WHERE status = 'RUNNING'")
    if len(running) != 1 or running[0][1] != KILL_JOBS[stage]:
        raise missed(f'RUNNING으로 남은 실행 {running}')
    if stage == 4:
        loading = environment.scalar("SELECT COUNT(*) FROM import_file WHERE status = 'LOADING' "
                                     'AND inserted_count + duplicate_count + conflict_count < row_count')
        if loading == '0':
            raise missed('적재 중이던 파일이 없습니다')
    if stage == 6:
        done, left = (int(value) for value in environment.sql(
            'SELECT IFNULL(SUM(t.processed), 0), IFNULL(SUM(NOT t.processed), 0) FROM settlement_run_target t '
            "JOIN settlement_run r ON r.id = t.run_id WHERE r.status = 'PREPARED' AND t.disposition = 'INCLUDED'")[0])
        if done + left == 1:
            raise SystemExit('⑥은 INCLUDED 대상이 둘 이상인 입력에서만 도중에 죽일 수 있습니다')
        if not done or not left:
            raise missed(f'처리 완료 {done}, 미처리 {left}')
    return running[0][0]


def _condition(stage, input_name, session):
    """죽일 때가 됐는지 보는 함수. 거듭 부른다."""
    if stage == 4:
        query = "SELECT COUNT(*) FROM import_file WHERE status = 'LOADING' AND inserted_count > 0"
        return lambda: session.row(query)[0] != '0'
    if stage == 6:
        query = ('SELECT COUNT(*) FROM settlement_item i JOIN settlement_run r ON r.id = i.run_id '
                 "WHERE r.status = 'PREPARED'")
        return lambda: session.row(query)[0] != '0'

    if input_name == 'mismatch':
        # 커밋된 이슈 수가 서로 다른 세 시점에 늘었다 = 이슈가 든 묶음이 셋 이상 커밋됐다
        query, needed = 'SELECT COUNT(*) FROM reconciliation_issue', 3
        changed = lambda old, new: int(new) > int(old)
    else:
        query = ("SELECT IFNULL((SELECT MAX(lease_until) FROM settlement_job_run "
                 "WHERE status = 'RUNNING' AND job_type = 'RECONCILE'), '-')")
        needed = 5
        changed = lambda old, new: old != '-' and new != '-' and old != new
    seen = {'value': session.row(query)[0], 'changes': 0}

    def reached():
        value = session.row(query)[0]
        if changed(seen['value'], value):
            seen['changes'] += 1
        seen['value'] = value
        return seen['changes'] >= needed

    return reached


def _kill_during(app, actions, stage, input_name):
    """단계를 다른 스레드에서 돌리다가 조건이 되면 앱을 SIGKILL한다."""
    errors = []

    def work():
        try:
            for action in actions:
                action()
        except BaseException as error:  # 앱이 죽어 연결이 끊기는 것이 정상이다
            errors.append(error)

    session = Session()
    reached = _condition(stage, input_name, session)
    worker = threading.Thread(target=work, daemon=True)
    worker.start()
    try:
        while not reached():
            if not worker.is_alive():
                if errors:
                    raise SystemExit(f'죽이기 전에 단계가 실패했습니다: {errors}')
                raise MissedKill(f'{KILL_STEPS[stage]}의 종료 시점을 놓쳤습니다: 죽이기 전에 단계가 끝났습니다')
        app.kill()
    finally:
        session.close()
    worker.join()


def kill_test(input_name, row_count, day, business_date, stage, open_app):
    """open_app()은 lease 1분의 앱을 띄운다. 돌려준 뒤에는 모든 단계가 끝나 있다."""
    steps = replay_steps(input_name, row_count, business_date)
    index = [name for name, _ in steps].index(KILL_STEPS[stage])
    with open_app() as app:
        for _, actions in steps[:index]:
            for action in actions:
                action()
        _kill_during(app, steps[index][1], stage, input_name)

    killed = confirm_killed_midway(stage)
    prepared = environment.sql("SELECT id FROM settlement_run WHERE status = 'PREPARED'")
    print(f'{KILL_STEPS[stage]} 도중 SIGKILL: 실행 {killed}, PREPARED 회차 {prepared}', flush=True)

    with open_app():
        while environment.scalar("SELECT COUNT(*) FROM settlement_job_run "
                                 "WHERE status = 'RUNNING' AND lease_until > UTC_TIMESTAMP(6)") != '0':
            day.check()
            time.sleep(2)
        for name, actions in steps[index:]:
            for action in actions:
                action()
            if input_name == 'two-day':
                check_two_day_step(name, business_date)

    expect('죽은 실행', f'SELECT status FROM settlement_job_run WHERE id = {killed}', [('ABANDONED',)])
    if stage == 6:
        expect('이어 간 회차', f'SELECT status FROM settlement_run WHERE id = {prepared[0][0]}', [('CLOSED',)])
    day.check()


# ---- 이슈가 많은 대사(B-13) ----

def issue_counts():
    return {f'{row[0]}/{row[1]}': int(row[2]) for row in environment.sql(
        'SELECT issue_type, status, COUNT(*) FROM reconciliation_issue GROUP BY issue_type, status')}


def _reconciled(name, row_count, day, business_date):
    result = measure(name, [job('RECONCILE', business_date)], row_count, day)
    result['issues'] = issue_counts()
    print('  이슈 ' + str(result['issues']), flush=True)
    return result


def issues_closed(row_count, day, business_date):
    """수동 종결한 이슈가 최대 1만 건 쌓인 상태의 대사."""
    db = environment.MOCK_DB['B']
    environment.sql("UPDATE mock_acquisition SET amount = amount + 100 WHERE kind = 'PURCHASE' "
                    f"AND result_status = 'ACQUIRED' ORDER BY request_id LIMIT {CLOSED_ISSUES}", db)
    for name, actions in replay_steps('normal', row_count, business_date):
        if name.startswith('import'):
            for action in actions:
                action()
    job('RECONCILE', business_date)()
    # 종결 API를 1만 번 부르는 대신 IssueCloseService가 남기는 것과 같은 모양을 SQL로 만든다
    environment.sql("""
INSERT INTO issue_closure (issue_id, expected_amount, actual_amount, reason, closed_by, closed_at)
  SELECT id, expected_amount, actual_amount, 'bench', 'bench', UTC_TIMESTAMP(6) FROM reconciliation_issue
  WHERE status = 'OPEN';
UPDATE reconciliation_issue i JOIN issue_closure c ON c.issue_id = i.id
  SET i.status = 'CLOSED', i.resolved_at = c.closed_at, i.resolution_ref = CONCAT('CLOSURE:', c.id)
  WHERE i.status = 'OPEN'""")
    return [_reconciled('reconcile-with-closed', row_count, day, business_date)]


def issues_missing(row_count, day, business_date):
    """B의 거래 내역과 매입 결과가 오지 않은 대사와, 그것이 풀리는 다음 대사."""
    for action in (job('IMPORT_TRANSACTIONS', business_date, 'A'), *jobs('IMPORT_PAYOUTS', business_date),
                   job('IMPORT_ACQUISITIONS', business_date, 'A')):
        action()
    results = [_reconciled('reconcile-missing', row_count, day, business_date)]
    job('IMPORT_TRANSACTIONS', business_date, 'B')()
    job('IMPORT_ACQUISITIONS', business_date, 'B')()
    results.append(_reconciled('reconcile-recovered', row_count, day, business_date))
    return results
