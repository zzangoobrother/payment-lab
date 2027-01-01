"""측정 입력. 앱 DB와 두 Mock DB에 같은 결제를 SQL로 넣는다. 건수와 순번이 같으면 금액과 ID가 항상 같다.

순번 n이 짝수면 결제사 A, 홀수면 B다. 승인의 주문·결제·Leg·시도·원장 ID는 모두 n이다.
"""
import csv
import hashlib
import io
from datetime import date, datetime, timedelta

import environment

MERCHANT = 'M001'
# 승인 시각은 영업일 00:00 UTC(한국 시간 09:00)부터 12시간에 고르게 편다
SPREAD_MICROS = 43_200 * 10 ** 6
ROUTE_POLICY_VERSION = '2026-12-20.1'

TWO_DAY_ROWS = 4000
TWO_DAY_PREVIOUS = 1600     # D-1 승인: 순번 1..1600
TWO_DAY_LAST = 3800         # D 승인: 순번 1601..3800
# D에 취소하는 D-1 승인 120건의 청구 상태. 순번 구간(처음, 끝, 상태, 보낸 횟수)
TWO_DAY_PREVIOUS_CLAIMS = ((1, 60, 'ACCEPTED', 1), (61, 80, 'REJECTED', 1),
                           (81, 100, 'UNKNOWN', 1), (101, 120, 'CREATED', 0))
TWO_DAY_CANCELED = list(range(1, 121)) + list(range(TWO_DAY_PREVIOUS + 1, TWO_DAY_PREVIOUS + 81))
CONFLICT_SEQUENCE = 121     # 원천 상충을 만드는 D-1의 B 승인(취소하지 않는다)
PARTIAL_MISSING = 30        # 첫 대사에서 A의 D 거래 내역에 빠지는 행 수

MISMATCH_TYPES = ('EXTERNAL_MISSING', 'INTERNAL_MISSING', 'ACQUISITION_AMOUNT_MISMATCH', 'NOT_ACQUIRED',
                  'DUPLICATE_ACQUISITION')


def uid(tag, n):
    """SQL의 uid와 같은 값. MySQL 9.7에는 MD5()가 없어 SHA-256의 앞 32자를 UUID 모양으로 자른다."""
    h = hashlib.sha256(f'{tag}{n}'.encode()).hexdigest()
    return f'{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}'


def sql_uid(tag, column):
    h = f"SHA2(CONCAT('{tag}',{column}),256)"
    return f"CONCAT_WS('-',SUBSTR({h},1,8),SUBSTR({h},9,4),SUBSTR({h},13,4),SUBSTR({h},17,4),SUBSTR({h},21,12))"


def amount(column):
    return f'(1000+({column}*37)%100000)'


def provider(column):
    return f"IF({column}%2=0,'A','B')"


def normal_counts(rows):
    """(승인 수, 취소 수). 승인 0.96N, 그중 앞 순번 0.04N을 취소한다."""
    cancels = rows * 4 // 100
    return rows - cancels, cancels


def mismatch_targets(rows):
    """유형별로 고칠 순번. 취소하지 않은 B의 승인에서 고르게 뽑아 유형을 번갈아 준다."""
    pays, cancels = normal_counts(rows)
    per_type = rows // 200
    candidates = [n for n in range(cancels + 1, pays + 1) if n % 2 == 1]
    need = per_type * len(MISMATCH_TYPES)
    if per_type < 1 or need > len(candidates):
        raise SystemExit(f'불일치 입력을 만들 수 없는 건수입니다: {rows}')
    chosen = [candidates[i * len(candidates) // need] for i in range(need)]
    return {kind: chosen[i::len(MISMATCH_TYPES)] for i, kind in enumerate(MISMATCH_TYPES)}


# ---- DB 비우기와 채우기 ----

def reset():
    """앱 DB는 새로 만들고(앱이 뜨면서 마이그레이션한다) Mock DB는 데이터만 지운다."""
    environment.sql('DROP DATABASE IF EXISTS payment_lab; CREATE DATABASE payment_lab', 'mysql')
    for db in environment.MOCK_DB.values():
        environment.sql('TRUNCATE mock_authorization; TRUNCATE mock_cancellation; TRUNCATE mock_acquisition; '
                        'DELETE FROM mock_payout_group; UPDATE mock_settlement_close SET closed_through = NULL', db)


def _sequence(first, last):
    environment.sql(f"""SET SESSION cte_max_recursion_depth = 1000000;
CREATE TABLE IF NOT EXISTS mockpg.bench_seq (n INT PRIMARY KEY);
TRUNCATE mockpg.bench_seq;
INSERT INTO mockpg.bench_seq WITH RECURSIVE s (n) AS
  (SELECT {first} UNION ALL SELECT n + 1 FROM s WHERE n < {last}) SELECT n FROM s""")


def approve(first, last, day):
    """순번 first..last의 카드 승인(결제 PAID, 시도 SUCCEEDED·WINDOWED, 원장)을 영업일 day에 넣는다."""
    _sequence(first, last)
    at = f"TIMESTAMPADD(MICROSECOND, (n - {first} + 1) * {SPREAD_MICROS // (last - first + 1)}, '{day} 00:00:00')"
    ext = f"CONCAT({provider('n')}, '-', {sql_uid('x', 'n')})"
    money = amount('n')
    # 주문과 결제가 서로를 가리키므로 넣는 동안만 외래키 검사를 끈다
    environment.sql(f"""
SET FOREIGN_KEY_CHECKS = 0;
INSERT INTO orders (id, order_ref, channel, member_id, amount, active_payment_id, created_at)
  SELECT n, CONCAT('B-', n), 'ONLINE', n % 1000 + 1, {money}, n, {at} FROM mockpg.bench_seq;
INSERT INTO payment (id, order_ref, channel, member_id, amount, currency, status, version, created_at, updated_at)
  SELECT n, CONCAT('B-', n), 'ONLINE', n % 1000 + 1, {money}, 'KRW', 'PAID', 1, {at}, {at} FROM mockpg.bench_seq;
INSERT INTO payment_leg (id, payment_id, method, amount, status, active_attempt_id, version)
  SELECT n, n, 'CARD', {money}, 'APPROVED', n, 1 FROM mockpg.bench_seq;
INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider, merchant_request_id, ext_tx_id, amount,
    status, version, created_at, updated_at, gateway_contract, route_policy_version)
  SELECT n, n, 'AUTHORIZE', 1, {provider('n')}, {sql_uid('r', 'n')}, {ext}, {money}, 'SUCCEEDED', 1, {at}, {at},
    'WINDOWED', '{ROUTE_POLICY_VERSION}' FROM mockpg.bench_seq;
INSERT INTO payment_entry (id, leg_id, attempt_id, action, amount, source_ref, created_at)
  SELECT n, n, n, 'AUTHORIZE', {money}, CONCAT({provider('n')}, ':', {ext}), {at} FROM mockpg.bench_seq""")
    for name, db in environment.MOCK_DB.items():
        environment.sql(f"""
INSERT INTO mock_authorization (request_id, status, amount, ext_tx_id, requested_at, created_at)
  SELECT {sql_uid('r', 'n')}, 'APPROVED', {money}, {ext}, {at}, {at} FROM mockpg.bench_seq
  WHERE {provider('n')} = '{name}'""", db)


def cancel(sequences, first_entry_id, day):
    """승인 순번 목록을 day에 취소한다. 취소의 원장·시도 ID는 first_entry_id부터 목록 순서다.

    취소 시각은 승인 시각을 day로 옮긴 것의 1분 뒤다.
    """
    environment.sql('CREATE TABLE IF NOT EXISTS mockpg.bench_cancel (n INT PRIMARY KEY, entry_id INT); '
                    'TRUNCATE mockpg.bench_cancel')
    # V15부터 전액 취소한 Leg는 누적 취소액이 Leg 금액이다. V15 전의 jar가 만든 DB에는 열이 없다
    has_canceled_amount = environment.sql(
        "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = 'payment_lab' "
        "AND table_name = 'payment_leg' AND column_name = 'canceled_amount'") != [['0']]
    canceled_amount = ', l.canceled_amount = l.amount' if has_canceled_amount else ''
    values = ','.join(f'({n},{first_entry_id + i})' for i, n in enumerate(sequences))
    environment.sql(f'INSERT INTO mockpg.bench_cancel VALUES {values}')
    at = f"TIMESTAMPADD(MINUTE, 1, TIMESTAMPADD(DAY, DATEDIFF('{day}', DATE(a.created_at)), a.created_at))"
    ext = f"CONCAT({provider('c.n')}, '-C-', {sql_uid('cx', 'c.n')})"
    source = 'mockpg.bench_cancel c JOIN payment_leg l ON l.id = c.n JOIN payment_attempt a ON a.id = c.n'
    environment.sql(f"""
INSERT INTO payment_attempt (id, leg_id, operation, attempt_no, provider, merchant_request_id, ext_tx_id, amount,
    status, version, created_at, updated_at, gateway_contract)
  SELECT c.entry_id, c.n, 'CANCEL', 1, {provider('c.n')}, {sql_uid('cr', 'c.n')}, {ext}, l.amount, 'SUCCEEDED', 1,
    {at}, {at}, 'WINDOWED' FROM {source};
INSERT INTO payment_entry (id, leg_id, attempt_id, action, amount, source_ref, created_at)
  SELECT c.entry_id, c.n, c.entry_id, 'CANCEL', l.amount, CONCAT('CANCEL:', {provider('c.n')}, ':', {ext}), {at}
  FROM {source};
UPDATE payment p JOIN mockpg.bench_cancel c ON c.n = p.id JOIN payment_attempt a ON a.id = c.entry_id
  SET p.status = 'CANCELED', p.updated_at = a.created_at;
UPDATE payment_leg l JOIN mockpg.bench_cancel c ON c.n = l.id
  SET l.status = 'CANCELED', l.active_attempt_id = c.entry_id{canceled_amount}""")
    for name, db in environment.MOCK_DB.items():
        environment.sql(f"""
INSERT INTO mock_cancellation (cancel_request_id, original_ext_tx_id, status, amount, cancel_ext_tx_id,
    requested_at, created_at, updated_at)
  SELECT c.merchant_request_id, o.ext_tx_id, 'CANCELED', c.amount, c.ext_tx_id, c.created_at, c.created_at,
    c.created_at
  FROM mockpg.bench_cancel t JOIN payment_lab.payment_attempt c ON c.id = t.entry_id
    JOIN payment_lab.payment_attempt o ON o.id = t.n
  WHERE c.provider = '{name}'""", db)


def seed_normal(rows, day):
    pays, cancels = normal_counts(rows)
    approve(1, pays, day)
    cancel(list(range(1, cancels + 1)), pays + 1, day)


def _claims(first, last, day, status, submit_count, kind='PURCHASE', entry='e.id'):
    """원장에 대응하는 매입 청구. 보낸 청구만 보낸 시각이 있다."""
    submitted = 'UTC_TIMESTAMP(6)' if submit_count else 'NULL'
    reject = "'TEST_REJECT'" if status == 'REJECTED' else 'NULL'
    return f"""
INSERT INTO acquisition_request (request_id, payment_entry_id, kind, provider, merchant_id, amount, status,
    reject_code, business_date, submit_count, submitted_at, version, created_at, updated_at)
  SELECT CONCAT('ACQ-', e.id), e.id, '{kind}', a.provider, '{MERCHANT}', e.amount, '{status}', {reject}, '{day}',
    {submit_count}, {submitted}, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)
  FROM payment_entry e JOIN payment_attempt a ON a.id = e.attempt_id
  WHERE {entry} BETWEEN {first} AND {last} ORDER BY e.id"""


def _mock_acquisitions(day, first, last, excluded_up_to=0):
    """ACCEPTED 청구의 Mock 접수 기록(매입 결과 ACQUIRED)과 지급 그룹."""
    for name, db in environment.MOCK_DB.items():
        group = f'{name}-PG-bench-{day}'
        environment.sql(f"""
INSERT INTO mock_payout_group (payout_group_id, merchant_id, acquisition_date)
  VALUES ('{group}', '{MERCHANT}', '{day}');
INSERT INTO mock_acquisition (request_id, kind, original_ext_tx_id, amount, merchant_id, requested_business_date,
    status, acquisition_date, result_status, external_acquisition_id, accepted_at, payout_group_id)
  SELECT r.request_id, 'PURCHASE', a.ext_tx_id, r.amount, '{MERCHANT}', '{day}', 'ACCEPTED', '{day}', 'ACQUIRED',
    CONCAT('{name}-ACQ-', {sql_uid('q', 'r.payment_entry_id')}), UTC_TIMESTAMP(6), '{group}'
  FROM payment_lab.acquisition_request r JOIN payment_lab.payment_attempt a ON a.id = r.payment_entry_id
  WHERE r.status = 'ACCEPTED' AND r.provider = '{name}'
    AND r.payment_entry_id BETWEEN {max(first, excluded_up_to + 1)} AND {last}""", db)


def fill_submit(rows, day):
    """①의 결과를 SQL로 채운다(--fast). 같은 날 취소한 승인과 취소는 NETTED, 나머지 승인은 ACCEPTED다."""
    pays, cancels = normal_counts(rows)
    environment.sql(';'.join([
        _claims(1, cancels, day, 'NETTED', 0),
        _claims(cancels + 1, pays, day, 'ACCEPTED', 1),
        _claims(pays + 1, rows, day, 'NETTED', 0, kind='REFUND'),
    ]))
    _mock_acquisitions(day, cancels + 1, pays)


def seed_previous_day(day):
    """이틀 입력의 D-1: 승인 1,600건과 그 청구, ACCEPTED 청구의 Mock 접수 기록(매입 영업일 D-1)."""
    approve(1, TWO_DAY_PREVIOUS, day)
    statements = [_claims(first, last, day, status, count)
                  for first, last, status, count in TWO_DAY_PREVIOUS_CLAIMS]
    statements.append(_claims(TWO_DAY_PREVIOUS_CLAIMS[-1][1] + 1, TWO_DAY_PREVIOUS, day, 'ACCEPTED', 1))
    environment.sql(';'.join(statements))
    _mock_acquisitions(day, 1, TWO_DAY_PREVIOUS)


def seed_day(day):
    """이틀 입력의 D: 승인 2,200건과 취소 200건(D-1 승인 120건, D 승인 80건)."""
    approve(TWO_DAY_PREVIOUS + 1, TWO_DAY_LAST, day)
    cancel(TWO_DAY_CANCELED, TWO_DAY_LAST + 1, day)


def break_provider_b(rows):
    """B의 Mock만 고쳐 불일치를 만든다. 매입 결과 중복은 ④ 뒤에 파일을 업로드해 넣는다."""
    targets = mismatch_targets(rows)

    def ids(kind, expression):
        return ','.join(f"'{expression(n)}'" for n in targets[kind])

    db = environment.MOCK_DB['B']
    environment.sql(f"""
DELETE FROM mock_authorization WHERE request_id IN ({ids('EXTERNAL_MISSING', lambda n: uid('r', n))});
UPDATE mock_acquisition SET amount = amount + 100
  WHERE request_id IN ({ids('ACQUISITION_AMOUNT_MISMATCH', lambda n: f'ACQ-{n}')});
UPDATE mock_acquisition SET result_status = 'NONE'
  WHERE request_id IN ({ids('NOT_ACQUIRED', lambda n: f'ACQ-{n}')})""", db)
    day = environment.sql('SELECT DATE(MIN(created_at)) FROM mock_authorization', db)[0][0]
    added = ','.join(
        f"('{uid('im', n)}', 'APPROVED', {1000 + (n * 37) % 100000}, 'B-IM-{uid('imx', n)}', "
        f"'{day} 01:00:00', '{day} 01:00:00')"
        for n in targets['INTERNAL_MISSING'])
    environment.sql('INSERT INTO mock_authorization (request_id, status, amount, ext_tx_id, requested_at, '
                    f'created_at) VALUES {added}', db)


# ---- 업로드하는 파일 ----

def rewrite_csv(content, change):
    """원천 CSV의 데이터 행을 change로 바꾸고 꼬리행의 행 수와 금액 합계를 다시 계산한다."""
    lines = list(csv.reader(io.StringIO(content.decode())))
    header, columns, data = lines[0], lines[1], lines[2:-1]
    data = change([dict(zip(columns, row)) for row in data])
    out = io.StringIO()
    writer = csv.writer(out, lineterminator='\n')
    writer.writerow(header)
    writer.writerow(columns)
    writer.writerows([row[column] for column in columns] for row in data)
    writer.writerow(['TRAILER', len(data), sum(int(row['amount']) for row in data)])
    return out.getvalue().encode()


def _require(count, expected):
    if count != expected:
        raise SystemExit(f'파일에서 고를 행이 {expected}건이어야 하는데 {count}건입니다')


def with_duplicate_acquisitions(content, rows):
    """외부 매입 ID만 다른 행을 더한 매입 결과 파일."""
    wanted = {f'ACQ-{n}' for n in mismatch_targets(rows)['DUPLICATE_ACQUISITION']}

    def change(data):
        extra = [dict(row, externalAcquisitionId=row['externalAcquisitionId'] + '-DUP')
                 for row in data if row['requestId'] in wanted]
        _require(len(extra), len(wanted))
        return data + extra

    return rewrite_csv(content, change)


def without_some_transactions(content):
    """A의 D 승인 가운데 취소하지 않은 30행을 뺀 거래 내역 파일."""
    even = [n for n in range(TWO_DAY_PREVIOUS + 81, TWO_DAY_LAST + 1) if n % 2 == 0][:PARTIAL_MISSING]
    wanted = {uid('r', n) for n in even}

    def change(data):
        kept = [row for row in data if row['merchantRequestId'] not in wanted]
        _require(len(data) - len(kept), PARTIAL_MISSING)
        return kept

    return rewrite_csv(content, change)


def with_shifted_time(content):
    """한 행의 시각만 1초 바꾼 거래 내역 파일. 같은 키의 내용이 달라 SOURCE_CONFLICT가 된다."""
    wanted = uid('r', CONFLICT_SEQUENCE)

    def change(data):
        matched = [row for row in data if row['merchantRequestId'] == wanted]
        _require(len(matched), 1)
        shifted = datetime.fromisoformat(matched[0]['occurredAt'].replace('Z', '+00:00')) + timedelta(seconds=1)
        matched[0]['occurredAt'] = shifted.isoformat().replace('+00:00', 'Z')
        return data

    return rewrite_csv(content, change)


def previous(day):
    return (date.fromisoformat(day) - timedelta(days=1)).isoformat()
