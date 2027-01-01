"""비교 대상 캡처(설계 6.1), 두 캡처의 비교, SQL 검산(B-3)."""
import json

import environment
import seed

CAPTURES = environment.WORK / 'captures'
SHOWN = 20
# 캡처하는 표. 표마다 한 행도 빠지지 않아야 한다
CAPTURED_TABLES = (
    'acquisition_request', 'reconciliation_issue', 'issue_closure', 'settlement_adjustment', 'settlement_run',
    'settlement_run_target', 'settlement_item', 'settlement_item_line', 'import_file', 'provider_transaction_record',
    'acquisition_record', 'payout_record', 'deposit_record', 'settlement_policy_version', 'settlement_job_run')

# source_ref와 해소 근거의 접두 가운데 업무 키로 되어 있거나, 결제 쪽 ID라 같은 덤프에서는 같은 것
UNCHANGED_PREFIXES = {'ENTRY', 'ACQREQ', 'RESERVATION', 'AUTH', 'CANCEL', 'ACQREC', 'PAYOUT', 'DEPOSIT', 'FILE'}
# 정산 테이블의 자동 증가 ID가 든 접두. 그 행의 업무 키로 바꾼다
ID_PREFIXES = {'TXREC', 'ACQREC_ID', 'PAYOUT_ID', 'IMPORT_FILE', 'CLOSURE'}


def normalize_ref(ref, ids):
    """값 안의 자동 증가 ID를 그 행의 업무 키로 바꾼다. ids는 접두 -> {ID -> 업무 키}다."""
    if ref is None:
        return None
    prefix, _, rest = ref.partition(':')
    if prefix in UNCHANGED_PREFIXES:
        return ref
    if prefix in ID_PREFIXES:
        return f'{prefix}:{ids[prefix][int(rest)]}'
    if prefix == 'SRC':
        # SRC:…:{파일 ID}:{줄}
        head, file_id, line = ref.rsplit(':', 2)
        return f"{head}:{ids['IMPORT_FILE'][int(file_id)]}:{line}"
    raise ValueError(f'모르는 접두입니다: {ref}')


# ---- 캡처 ----

def rows(text):
    """행마다 {컬럼: 값} 하나다. NULL은 None이다."""
    return environment.sql_rows(text)


def keyed(items, key):
    table = {}
    for item in items:
        name = key(item)
        if name in table:
            raise SystemExit(f'비교 키가 겹칩니다: {name}')
        table[name] = {column: value for column, value in item.items() if column != 'id'}
    return table


def slash(*parts):
    return '/'.join(str(part) for part in parts)


def require_references(items, column, what):
    """외래 키가 없는 참조가 가리키는 행이 없으면 캡처하지 않는다. 확인에 쓴 column은 뺀다."""
    broken = [item for item in items if item.pop(column, '0') == '1']
    if broken:
        raise SystemExit(f'캡처 실패: {what}. {len(broken)}행, 첫 행 {broken[0]}')
    return items


def require_complete(tables):
    """조인에서 조용히 빠진 행이 없는지 표의 행 수와 대조한다."""
    counted = rows('SELECT ' + ', '.join(f'(SELECT COUNT(*) FROM {t}) {t}' for t in CAPTURED_TABLES))[0]
    short = [f'{t} {len(tables[t])}/{counted[t]}' for t in CAPTURED_TABLES if len(tables[t]) != int(counted[t])]
    if short:
        raise SystemExit('캡처 실패: 표의 행 수와 다릅니다(캡처/표): ' + ', '.join(short))


def number_within(items, group, column):
    """저장(ID) 순서대로 받은 행에 group 안의 순서를 column 값으로 붙인다. ID 자체는 비교하지 않기 때문이다."""
    groups = (group,) if isinstance(group, str) else group
    counts = {}
    numbered = []
    for item in items:
        name = tuple(item[c] for c in groups)
        counts[name] = counts.get(name, 0) + 1
        numbered.append(dict(item, **{column: counts[name]}))
    return numbered


def line_table(lines):
    """확정 행. 내용과 함께 항목 안의 순서도 같아야 한다(설계 5.5)."""
    return keyed(number_within(lines, 'source_ref', 'line_order'),
                 lambda r: slash(r['source_ref'], r['external_acquisition_id']))


def id_keys():
    """자동 증가 ID -> 업무 키."""
    def mapping(query):
        return {int(row['id']): row['k'] for row in rows(query)}

    ids = {
        'TXREC': mapping("SELECT id, CONCAT_WS('/', provider, kind, ext_tx_id) k FROM provider_transaction_record"),
        'ACQREC_ID': mapping("SELECT id, CONCAT_WS('/', provider, external_acquisition_id) k FROM acquisition_record"),
        'PAYOUT_ID': mapping("SELECT id, CONCAT_WS('/', provider, payout_group_id) k FROM payout_record"),
        'IMPORT_FILE': mapping(
            "SELECT id, CONCAT_WS('/', source_type, source, business_date, content_hash) k FROM import_file"),
    }
    ids['CLOSURE'] = {
        int(row['id']): slash(row['stage'], normalize_ref(row['source_ref'], ids), row['issue_type'])
        for row in rows('SELECT c.id, i.stage, i.source_ref, i.issue_type FROM issue_closure c '
                        'JOIN reconciliation_issue i ON i.id = c.issue_id')}
    return ids


def job_runs():
    runs = rows('SELECT job_type, business_date, scope, status, summary, failure_code FROM settlement_job_run '
                'ORDER BY id')
    for run in runs:
        summary = json.loads(run['summary']) if run['summary'] else {}
        run['summary'] = {k: v for k, v in summary.items() if k not in ('settlementRunId', 'importFileId')}
    return {f'{index:04d}': run for index, run in enumerate(runs, 1)}


def capture_tables():
    ids = id_keys()
    tables = {}

    requests = rows('SELECT request_id, payment_entry_id, kind, provider, merchant_id, amount, status, reject_code, '
                    'business_date, submit_count, submitted_at IS NOT NULL submitted, version '
                    'FROM acquisition_request ORDER BY id')
    for order, row in enumerate(requests, 1):
        row['creation_order'] = order
    tables['acquisition_request'] = keyed(requests, lambda r: r['request_id'])

    issues = rows('SELECT stage, source_ref, issue_type, status, expected_amount, actual_amount, difference, '
                  'provider, payment_id, business_date, detail, resolution_ref, opened_at IS NOT NULL opened, '
                  'resolved_at IS NOT NULL resolved FROM reconciliation_issue')
    for row in issues:
        row['source_ref'] = normalize_ref(row['source_ref'], ids)
        row['resolution_ref'] = normalize_ref(row['resolution_ref'], ids)
    tables['reconciliation_issue'] = keyed(issues, lambda r: slash(r['stage'], r['source_ref'], r['issue_type']))

    closures = rows('SELECT c.id, c.expected_amount, c.actual_amount, c.reason, a.adjustment_ref, c.closed_by '
                    'FROM issue_closure c LEFT JOIN settlement_adjustment a ON a.id = c.adjustment_id ORDER BY c.id')
    tables['issue_closure'] = keyed(closures, lambda r: ids['CLOSURE'][int(r['id'])])

    tables['settlement_adjustment'] = keyed(rows(
        'SELECT a.adjustment_ref, i.source_ref target_item, l.external_acquisition_id target_line, a.amount, '
        'a.reason, a.created_by FROM settlement_adjustment a JOIN settlement_item i ON i.id = a.target_item_id '
        'LEFT JOIN settlement_item_line l ON l.id = a.target_line_id'), lambda r: r['adjustment_ref'])

    tables['settlement_run'] = keyed(rows(
        'SELECT business_date, revision, status, policy_version, snapshot_hash, item_count, prepared_by, '
        'prepare_reason, closed_at IS NOT NULL closed, aborted_by, abort_reason FROM settlement_run'),
        lambda r: slash(r['business_date'], r['revision']))

    # 회차 안의 저장 순서를 함께 비교한다(ID 자체는 비교하지 않는다)
    run_columns = ('business_date', 'revision')
    tables['settlement_run_target'] = keyed(number_within(require_references(rows(
        'SELECT r.business_date, r.revision, t.source_ref, t.kind, t.disposition, t.exclusion_reason, t.provider, '
        't.payout_group_id, a.adjustment_ref, t.open_issue_count, t.closed_issue_count, t.processed, '
        't.adjustment_id IS NOT NULL AND a.id IS NULL missing_adjustment '
        'FROM settlement_run_target t JOIN settlement_run r ON r.id = t.run_id '
        'LEFT JOIN settlement_adjustment a ON a.id = t.adjustment_id ORDER BY t.id'), 'missing_adjustment', '회차 대상이 가리키는 조정이 없습니다'), run_columns, 'target_order'),
        lambda r: slash(r['business_date'], r['revision'], r['source_ref']))

    item_columns = ('kind', 'source_ref', 'provider', 'payout_group_id', 'expected_date', 'payout_status',
                    'purchase_sum', 'refund_sum', 'our_net', 'policy_version', 'fee_rate', 'our_fee', 'payout_net',
                    'payout_fee', 'payout_gross', 'expected_deposit', 'closed_issue_count', 'adjustment_ref',
                    'external_acquisition_id', 'amount', 'reason')
    # 다음 마감은 adjustment_ref가 아니라 adjustment_id로 조정의 반영 여부를 본다. 그 ID가 가리키는 조정도 비교한다
    tables['settlement_item'] = keyed(number_within(require_references(rows(
        f"SELECT r.business_date, r.revision, {', '.join('i.' + c for c in item_columns)}, "
        'a.adjustment_ref adjustment_by_id, i.adjustment_id IS NOT NULL AND a.id IS NULL missing_adjustment '
        'FROM settlement_item i JOIN settlement_run r ON r.id = i.run_id '
        'LEFT JOIN settlement_adjustment a ON a.id = i.adjustment_id ORDER BY i.id'),
        'missing_adjustment', '회차 항목이 가리키는 조정이 없습니다'), run_columns, 'item_order'),
        lambda r: r['source_ref'])

    # acquisition_record_id에는 외래 키가 없다. 내부 조인이면 없는 결과를 가리키는 행이 캡처에서 사라진다
    tables['settlement_item_line'] = line_table(require_references(rows(
        'SELECT i.source_ref, l.external_acquisition_id, l.request_id, l.kind, l.result_amount, l.request_amount, '
        'l.payment_entry_id, l.payment_id, l.counted, l.exclusion, a.provider record_provider, '
        'a.external_acquisition_id record_key, a.id IS NULL missing_record FROM settlement_item_line l '
        'LEFT JOIN settlement_item i ON i.id = l.item_id '
        'LEFT JOIN acquisition_record a ON a.id = l.acquisition_record_id ORDER BY l.id'),
        'missing_record', '마감 행이 가리키는 매입 결과가 없습니다'))

    tables['import_file'] = keyed(rows(
        'SELECT source_type, source, business_date, content_hash, row_count, inserted_count, duplicate_count, '
        'conflict_count, status, reject_reason, completeness, imported_by, reconciled_at IS NOT NULL reconciled, '
        'downloaded_at IS NOT NULL downloaded FROM import_file'),
        lambda r: slash(r['source_type'], r['source'], r['business_date'], r['content_hash']))

    for table, columns, key in (
            ('provider_transaction_record',
             'provider, kind, ext_tx_id, merchant_request_id, original_ext_tx_id, amount, occurred_at, business_date',
             ('provider', 'kind', 'ext_tx_id')),
            ('acquisition_record',
             'provider, external_acquisition_id, request_id, kind, amount, status, reject_code, acquired_at, '
             'business_date, preceded_submission, original_ext_tx_id, payout_group_id',
             ('provider', 'external_acquisition_id')),
            ('payout_record',
             'provider, payout_group_id, merchant_id, business_date, expected_date, net_amount, fee_amount, currency, '
             'status', ('provider', 'payout_group_id')),
            ('deposit_record', 'bank_account_ref, bank_transaction_id, payout_ref, actual_date, amount',
             ('bank_account_ref', 'bank_transaction_id'))):
        records = rows(f'SELECT {columns}, line_no, import_file_id FROM {table} ORDER BY id')
        for row in records:
            row['import_file_id'] = ids['IMPORT_FILE'][int(row['import_file_id'])]
        # 중복 매입은 ID가 앞선 결과를 인정하므로 파일 안의 생성 순서가 순매입액을 바꿀 수 있다(설계 5.1, 5.7)
        if table in ('acquisition_record', 'provider_transaction_record'):
            records = number_within(records, 'import_file_id', 'record_order')
        tables[table] = keyed(records, lambda r, key=key: slash(*(r[c] for c in key)))

    tables['settlement_policy_version'] = keyed(rows(
        'SELECT version, effective_from, reconciled_at IS NOT NULL reconciled FROM settlement_policy_version'),
        lambda r: r['version'])

    tables['settlement_job_run'] = job_runs()
    require_complete(tables)
    return tables


def save(label, **meta):
    CAPTURES.mkdir(parents=True, exist_ok=True)
    tables = capture_tables()
    (CAPTURES / f'{label}.json').write_text(json.dumps({'meta': meta, 'tables': tables}, ensure_ascii=False))
    print('캡처 ' + label + ': ' + ', '.join(f'{name} {len(table)}' for name, table in tables.items() if table))


# ---- 비교 ----

def differences(left, right, skip=()):
    """두 캡처의 다른 점. 표와 키 순서로 정렬한다."""
    found = []
    for table in sorted(set(left['tables']) | set(right['tables'])):
        if table in skip:
            continue
        a = left['tables'].get(table, {})
        b = right['tables'].get(table, {})
        for key in sorted(set(a) | set(b)):
            if key not in b:
                found.append(f'[{table}] {key}: 오른쪽에 없음')
            elif key not in a:
                found.append(f'[{table}] {key}: 왼쪽에 없음')
            elif a[key] != b[key]:
                changed = ', '.join(f'{column} {a[key].get(column)!r} != {b[key].get(column)!r}'
                                    for column in sorted(set(a[key]) | set(b[key]))
                                    if a[key].get(column) != b[key].get(column))
                found.append(f'[{table}] {key}: {changed}')
    return found


def compare(left, right, without_runs=False):
    """다르면 첫 차이 20개를 보이고 1을 돌려준다. 입력, 건수, 영업일이 다르면 비교하지 않고 1이다."""
    loaded = [json.loads((CAPTURES / f'{label}.json').read_text()) for label in (left, right)]
    metas = [capture.get('meta', {}) for capture in loaded]
    print(f"jar_sha256: left={metas[0].get('jar_sha256')} right={metas[1].get('jar_sha256')}")
    mismatched = [key for key in ('input', 'rows', 'day') if metas[0].get(key) != metas[1].get(key)]
    if mismatched:
        print(f'비교할 수 없음: {left}와 {right}의 ' + ', '.join(
            f'{key}가 다릅니다({metas[0].get(key)} != {metas[1].get(key)})' for key in mismatched))
        return 1
    found = differences(*loaded, skip=('settlement_job_run',) if without_runs else ())
    if not found:
        compared = sum(len(table) for name, table in loaded[0]['tables'].items()
                       if not (without_runs and name == 'settlement_job_run'))
        print(f'차이 없음: {left} == {right} ({compared}행)')
        return 0
    print(f'차이 {len(found)}건: {left} != {right}')
    for line in found[:SHOWN]:
        print('  ' + line)
    return 1


# ---- 검산 ----

def expected_issues(input_name, row_count):
    """입력에서 규칙으로 정해지는 미해소 이슈 수. (유형, 상태) -> 건수."""
    expected = {('NOT_DEPOSITED', 'WAITING'): 2}
    if input_name == 'mismatch':
        per_type = row_count // 200
        for kind in seed.MISMATCH_TYPES:
            expected[(kind, 'WAITING' if kind == 'NOT_ACQUIRED' else 'OPEN')] = per_type
        expected[('PAYOUT_GROSS_MISMATCH', 'OPEN')] = 1
    return expected


def audit(input_name, row_count):
    """앱을 거치지 않은 SQL 검산. 어긋난 것의 설명 목록을 돌려준다."""
    failures = []

    def check(name, actual, expected):
        if actual != expected:
            failures.append(f'{name}: 기대 {expected}, 실제 {actual}')

    def number(query):
        return int(environment.scalar(query))

    def pairs(query):
        return {tuple(row[:-1]): int(row[-1]) for row in environment.sql(query)}

    pays, cancels = seed.normal_counts(row_count)
    accepted = pays - cancels
    check('① 카드 원장', number('SELECT COUNT(*) FROM payment_entry WHERE attempt_id IS NOT NULL'), row_count)
    check('① 청구', number('SELECT COUNT(*) FROM acquisition_request'), row_count)
    check('② 청구 상태', pairs('SELECT status, COUNT(*) FROM acquisition_request GROUP BY status'),
          {('NETTED',): 2 * cancels, ('ACCEPTED',): accepted})
    if input_name == 'normal':
        check('② 매입 결과', number("SELECT COUNT(*) FROM acquisition_record WHERE status = 'ACQUIRED'"), accepted)
        check('② 확정 행', number('SELECT COUNT(*) FROM settlement_item_line'), accepted)
        # 상태와 무관하게 센다. 보내지 않은 청구의 결과가 섞이면 걸린다
        check('② 전체 매입 결과', number('SELECT COUNT(*) FROM acquisition_record'),
              number('SELECT COUNT(*) FROM acquisition_request WHERE submit_count > 0'))
    check('② 확정 행의 매입 ID 중복', number(
        'SELECT COUNT(*) FROM (SELECT i.provider, l.external_acquisition_id FROM settlement_item_line l '
        'JOIN settlement_item i ON i.id = l.item_id GROUP BY 1, 2 HAVING COUNT(*) > 1) d'), 0)
    check('② 확정 행의 원장 중복', number(
        'SELECT COUNT(*) FROM (SELECT payment_entry_id FROM settlement_item_line WHERE payment_entry_id IS NOT NULL '
        'GROUP BY payment_entry_id HAVING COUNT(*) > 1) d'), 0)

    # 마감 행의 원장 연결. payment_entry_id는 해시에 없어 비었거나 다른 원장을 가리켜도 해시가 같다
    scope = " AND i.provider = 'A'" if input_name == 'mismatch' else ''
    lines = 'SELECT COUNT(*) FROM settlement_item_line l JOIN settlement_item i ON i.id = l.item_id'
    if input_name == 'mismatch':
        # A의 행이 없으면 아래 연결 검사가 빈 채로 통과한다. A의 승인은 취소하지 않은 것의 절반(0.46N)이다
        check('② A의 확정 행 수', number(f'{lines} WHERE TRUE{scope}'), accepted // 2)
        check('② B의 확정 행 수', number(f"{lines} WHERE i.provider = 'B'"), 0)
    check('② 확정 행의 원장 미연결', number(f'{lines} WHERE l.payment_entry_id IS NULL{scope}'), 0)
    check('② 확정 행의 원장 연결 일치', number(
        f'{lines} '
        'JOIN acquisition_record a ON a.id = l.acquisition_record_id AND a.provider = i.provider '
        'AND a.external_acquisition_id = l.external_acquisition_id AND a.request_id = l.request_id '
        'AND a.amount = l.result_amount '
        'JOIN acquisition_request r ON r.provider = a.provider AND r.request_id = a.request_id '
        'AND r.amount = l.request_amount AND r.payment_entry_id = l.payment_entry_id '
        'JOIN payment_entry e ON e.id = r.payment_entry_id AND e.amount = r.amount '
        f'JOIN payment_leg g ON g.id = e.leg_id AND g.payment_id = l.payment_id WHERE TRUE{scope}'),
        number(f'{lines} WHERE TRUE{scope}'))

    check('② 상태가 다른 확정 행', number(
        f'{lines} JOIN acquisition_record a ON a.id = l.acquisition_record_id '
        'JOIN acquisition_request r ON r.provider = a.provider AND r.request_id = a.request_id '
        f"WHERE (a.status <> 'ACQUIRED' OR r.status <> 'ACCEPTED'){scope}"), 0)
    check('② 제외된 확정 행', number(f'{lines} WHERE (NOT l.counted OR l.exclusion IS NOT NULL){scope}'), 0)

    # 전액 취소(CANCEL 원장의 합 = 승인 금액)된 Leg만 매입에서 빠진다. 일부 취소한 Leg는 승인 원금으로 청구한다.
    # V15 전의 jar가 만든 DB에도 돌아야 하므로 원장만 본다
    ledger = pairs(
        'SELECT a.provider, SUM(e.amount) FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id '
        "WHERE e.action = 'AUTHORIZE' AND e.amount <> (SELECT COALESCE(SUM(c.amount), 0) FROM payment_entry c "
        "WHERE c.leg_id = e.leg_id AND c.action = 'CANCEL') GROUP BY a.provider")
    if input_name == 'mismatch':
        ledger.pop(('B',), None)
    check('③ 항목의 매입 합계', pairs(
        "SELECT provider, SUM(purchase_sum) FROM settlement_item WHERE kind = 'GROUP' GROUP BY provider"), ledger)

    if input_name == 'normal':
        check('③ 항목의 환불 합계', pairs(
            "SELECT provider, SUM(refund_sum) FROM settlement_item WHERE kind = 'GROUP' GROUP BY provider"),
            {provider: 0 for provider in ledger})
        check('③ 항목의 순매입액', pairs(
            "SELECT provider, SUM(our_net) FROM settlement_item WHERE kind = 'GROUP' GROUP BY provider"), ledger)

    check('④ 미해소 이슈', pairs(
        "SELECT issue_type, status, COUNT(*) FROM reconciliation_issue WHERE status IN ('WAITING', 'OPEN') "
        'GROUP BY issue_type, status'), expected_issues(input_name, row_count))

    check('⑤ 회차 상태', pairs('SELECT status, COUNT(*) FROM settlement_run GROUP BY status'), {('CLOSED',): 1})
    check('⑤ 미처리 대상', number(
        "SELECT COUNT(*) FROM settlement_run_target WHERE disposition = 'INCLUDED' AND NOT processed"), 0)
    targets = {tuple(row) for row in environment.sql(
        "SELECT provider, disposition, IFNULL(exclusion_reason, '-') FROM settlement_run_target")}
    check('⑤ 대상', targets, {('A', 'INCLUDED', '-'),
                            ('B', 'EXCLUDED', 'OPEN_ISSUE') if input_name == 'mismatch' else ('B', 'INCLUDED', '-')})
    return failures
