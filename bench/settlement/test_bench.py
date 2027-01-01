"""측정 도구의 순수 함수 단위 테스트. Docker 없이 돈다: cd bench/settlement && python3 -m unittest -v"""
import contextlib
import io
import json
import pathlib
import signal
import sqlite3
import subprocess
import tempfile
import threading
import time
import unittest
from datetime import datetime
from unittest import mock

import bench
import compare
import environment
import seed
import stages


PREFLIGHT = bench.preflight


def kst(hour, minute):
    return datetime(2026, 12, 26, hour, minute, tzinfo=environment.KST)


class TimeRuleTest(unittest.TestCase):

    def test_refuses_near_midnight(self):
        self.assertTrue(environment.can_start(kst(20, 59)))
        self.assertFalse(environment.can_start(kst(21, 1)))

    def test_dump_is_bound_to_its_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            dumps = pathlib.Path(tmp)
            (dumps / 'normal-10-after.sql').write_text('-- dump')
            (dumps / 'normal-10-after.json').write_text(json.dumps({'made': '2026-12-25', 'day': '2026-12-24'}))
            with mock.patch.object(environment, 'DUMPS', dumps), \
                    mock.patch.object(environment, 'mysql_load') as load:
                with self.assertRaises(SystemExit):
                    environment.restore('normal-10-after', now=kst(10, 0))
                load.assert_not_called()


class LeaseGapTest(unittest.TestCase):

    def test_lease_gap_adds_observation_error(self):
        self.assertAlmostEqual(1.7 + 0.7, stages.lease_gap([0, 0.5, 1.2, 1.7], [0, 1.7]))


class NormalizeTest(unittest.TestCase):

    IDS = {
        'TXREC': {7: 'A/AUTH/tx1'},
        'ACQREC_ID': {8: 'A/acq1'},
        'PAYOUT_ID': {9: 'A/pg1'},
        'IMPORT_FILE': {10: 'TRANSACTIONS/A/2026-12-25/hash'},
        'CLOSURE': {11: 'DEPOSIT/PAYOUT:A:pg1/NOT_DEPOSITED'},
    }

    def test_normalize_replaces_ids(self):
        replaced = {
            'TXREC:7': 'TXREC:A/AUTH/tx1',
            'ACQREC_ID:8': 'ACQREC_ID:A/acq1',
            'PAYOUT_ID:9': 'PAYOUT_ID:A/pg1',
            'IMPORT_FILE:10': 'IMPORT_FILE:TRANSACTIONS/A/2026-12-25/hash',
            'CLOSURE:11': 'CLOSURE:DEPOSIT/PAYOUT:A:pg1/NOT_DEPOSITED',
            'SRC:TRANSACTIONS:B:AUTH:tx9:10:3': 'SRC:TRANSACTIONS:B:AUTH:tx9:TRANSACTIONS/A/2026-12-25/hash:3',
        }
        for ref, expected in replaced.items():
            self.assertEqual(expected, compare.normalize_ref(ref, self.IDS), ref)
        for ref in ('ENTRY:5', 'ACQREQ:ACQ-5', 'AUTH:A:r1', 'CANCEL:A:r2', 'ACQREC:A:acq1', 'PAYOUT:A:pg1',
                    'DEPOSIT:BANK-001:t1', 'FILE:PAYOUTS:A:2026-12-25'):
            self.assertEqual(ref, compare.normalize_ref(ref, self.IDS), ref)
        self.assertIsNone(compare.normalize_ref(None, self.IDS))
        with self.assertRaises(ValueError):
            compare.normalize_ref('WHAT:1', self.IDS)


class ExpectationTest(unittest.TestCase):

    def test_mismatch_expectation(self):
        expected = compare.expected_issues('mismatch', 100000)
        self.assertEqual(2503, sum(expected.values()))
        self.assertEqual({
            ('EXTERNAL_MISSING', 'OPEN'): 500,
            ('INTERNAL_MISSING', 'OPEN'): 500,
            ('ACQUISITION_AMOUNT_MISMATCH', 'OPEN'): 500,
            ('PAYOUT_GROSS_MISMATCH', 'OPEN'): 1,
            ('NOT_ACQUIRED', 'WAITING'): 500,
            ('DUPLICATE_ACQUISITION', 'OPEN'): 500,
            ('NOT_DEPOSITED', 'WAITING'): 2,
        }, expected)


class DumpTest(unittest.TestCase):

    def test_failed_dump_is_gone(self):
        for failure in (mock.Mock(returncode=1), KeyboardInterrupt()):
            with tempfile.TemporaryDirectory() as tmp:
                dumps = pathlib.Path(tmp)
                (dumps / 'normal-10-after.sql').write_text('옛 덤프')
                (dumps / 'normal-10-after.json').write_text(json.dumps({'made': '2026-12-26'}))
                day = mock.Mock(started='2026-12-26', business_date='2026-12-25')
                with mock.patch.object(environment, 'DUMPS', dumps), \
                        mock.patch.object(environment, 'mysql_command', return_value=['mysqldump']), \
                        mock.patch.object(environment.subprocess, 'run', side_effect=[failure]):
                    with self.assertRaises((SystemExit, KeyboardInterrupt)):
                        environment.dump('normal-10-after', day)
                    with self.assertRaises(SystemExit):
                        environment.dump_info('normal-10-after', now=kst(10, 0))
                self.assertEqual([], list(dumps.iterdir()))

    def test_mismatch_inherits_fast(self):
        args = bench.parser().parse_args(['prepare', 'mismatch', '--rows', '400', '--jar', 'x.jar'])
        with mock.patch.object(environment, 'restore', return_value={'fast': True}), \
                mock.patch.object(environment, 'discard_dump'), \
                mock.patch.object(environment, 'analyze'), \
                mock.patch.object(environment, 'dump') as dump, \
                mock.patch.object(bench.seed, 'break_provider_b'):
            bench.prepare(args, mock.Mock())
        self.assertTrue(dump.call_args.kwargs['fast'])


class DiskTest(unittest.TestCase):
    """덤프와 복원이 binlog로 디스크를 채우지 않고, 가득 차면 기다리지 않고 끝난다."""

    def test_binlogs_are_reset_after_restore(self):
        calls = []
        with mock.patch.object(environment, 'dump_info', return_value={}), \
                mock.patch.object(environment, 'mysql_load', side_effect=lambda path: calls.append('load')), \
                mock.patch.object(environment, 'analyze', side_effect=lambda: calls.append('analyze')), \
                mock.patch.object(environment, 'sql', side_effect=lambda text, db: calls.append(text)):
            environment.restore('normal-10-after')
        self.assertEqual(['load', 'analyze', 'RESET BINARY LOGS AND GTIDS'], calls)

    def test_binlogs_are_reset_after_successful_dump_only(self):
        for code in (0, 1):
            with tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(environment, 'DUMPS', pathlib.Path(tmp)), \
                    mock.patch.object(environment, 'mysql_command', return_value=['mysqldump']), \
                    mock.patch.object(environment.subprocess, 'run', return_value=mock.Mock(returncode=code)), \
                    mock.patch.object(environment, 'reset_binlogs') as reset:
                with contextlib.suppress(SystemExit):
                    environment.dump('normal-10-after', mock.Mock(started='d', business_date='d'))
            self.assertEqual(1 - code, reset.call_count, code)

    def test_refuses_to_start_with_little_free_disk(self):
        def df(available_kb):
            return mock.Mock(returncode=0, stdout='Filesystem 1024-blocks Used Available Capacity Mounted on\n'
                                                  f'/dev/vda1 61000000 1 {available_kb} 1% /var/lib/mysql\n')

        with mock.patch.object(environment, 'mysql_command', return_value=['df']):
            with mock.patch.object(environment.subprocess, 'run', return_value=df(10 * 1024 ** 2)):
                environment.require_free_disk()
            with mock.patch.object(environment.subprocess, 'run', return_value=df(10 * 1024 ** 2 - 1)), \
                    self.assertRaisesRegex(SystemExit, '여유'):
                environment.require_free_disk()

    def test_preflight_checks_free_disk(self):
        args = bench.parser().parse_args(['prepare', 'mismatch', '--rows', '400', '--jar', __file__])
        with mock.patch.object(environment, 'dump_info'), mock.patch.object(environment, 'sql'), \
                mock.patch.object(environment, 'require_free_disk', side_effect=SystemExit('여유')), \
                self.assertRaisesRegex(SystemExit, '여유'):
            PREFLIGHT(args)

    def watch(self, stalled):
        fired, checked = threading.Event(), threading.Event()

        def count():
            checked.set()
            return stalled

        errors = io.StringIO()
        with mock.patch.object(environment, 'stalled_commits', side_effect=count), \
                mock.patch.object(environment, 'free_bytes', return_value=0), \
                contextlib.redirect_stderr(errors), \
                environment.CommitWatch(on_stall=fired.set, interval=0.01):
            self.assertTrue(checked.wait(5))
            if stalled:
                self.assertTrue(fired.wait(5))
        return fired.is_set(), errors.getvalue()

    def test_stalled_commit_stops_the_measurement(self):
        fired, message = self.watch(1)
        self.assertTrue(fired)
        self.assertIn('COMMIT', message)
        self.assertEqual((False, ''), self.watch(0))

    def test_interrupt_breaks_a_blocked_main_thread(self):
        previous = signal.signal(signal.SIGTERM, bench.terminate)
        try:
            timer = threading.Timer(0.1, environment.interrupt_main)
            started = time.monotonic()
            with self.assertRaises(SystemExit):
                timer.start()
                subprocess.run(['sleep', '30'])
            self.assertLess(time.monotonic() - started, 10)
        finally:
            signal.signal(signal.SIGTERM, previous)

    def test_measurement_runs_under_commit_watch(self):
        args = bench.parser().parse_args(['replay', 'normal', '--rows', '400', '--jar', 'x', '--label', 'l'])
        with mock.patch.object(environment, 'Day'), mock.patch.object(bench, 'preflight'), \
                mock.patch.object(bench, 'outputs', return_value=[]), \
                mock.patch.object(environment, 'CommitWatch') as watch, \
                mock.patch.dict(bench.MEASUREMENTS, replay=mock.Mock(return_value=0)):
            self.assertEqual(0, bench.measurement(args))
        watch.return_value.__enter__.assert_called_once()


class OutputTest(unittest.TestCase):
    """실패한 측정은 비교에 쓸 수 있는 캡처와 결과를 남기지 않는다."""

    ARGS = ['replay', 'normal', '--rows', '400', '--jar', 'x.jar', '--label', 'old']

    @contextlib.contextmanager
    def outputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            captures, results = pathlib.Path(tmp, 'captures'), pathlib.Path(tmp, 'results')
            for directory in (captures, results):
                directory.mkdir()
                (directory / 'old.json').write_text('{}')
            with mock.patch.object(compare, 'CAPTURES', captures), \
                    mock.patch.object(stages, 'RESULTS', results), \
                    mock.patch.object(environment, 'lock'), \
                    mock.patch.object(environment, 'Day'), \
                    mock.patch.object(bench, 'preflight'):
                yield [captures / 'old.json', results / 'old.json']

    def test_refused_command_keeps_old_outputs(self):
        rows = ['replay', 'normal', '--rows', '401', '--jar', 'x.jar', '--label', 'old']
        two_day = ['replay', 'two-day', '--rows', '400', '--jar', 'x.jar', '--label', 'old']
        for argv, late in ((rows, False), (two_day, False), (self.ARGS, True)):
            with self.outputs() as files:
                if late:
                    environment.Day.side_effect = SystemExit('21시 이후')
                with self.assertRaises(SystemExit):
                    bench.main(argv)
                self.assertEqual([True, True], [file.exists() for file in files], argv)

    def test_command_that_cannot_start_keeps_old_outputs(self):
        def stopped(*args, **kwargs):
            raise SystemExit('거부')

        today = environment.today()
        with tempfile.TemporaryDirectory() as tmp:
            jar, dumps = pathlib.Path(tmp, 'x.jar'), pathlib.Path(tmp, 'dumps')
            jar.write_bytes(b'jar')
            dumps.mkdir()
            argv = ['replay', 'normal', '--rows', '400', '--jar', str(jar), '--label', 'old']
            typo = argv[:5] + [str(jar) + 'r'] + argv[6:]
            # (이름, 인자, 덤프를 만든 날, 포트 사용 중, MySQL, 옛 파일이 남는가)
            cases = (('jar 오타', typo, today, False, None, True),
                     ('덤프 없음', argv, None, False, None, True),
                     ('어제 덤프', argv, '2000-01-01', False, None, True),
                     ('포트 사용 중', argv, today, True, None, True),
                     ('MySQL 미기동', argv, today, False, stopped, True),
                     ('시작한 뒤의 실패', argv, today, False, None, False))
            for case, command, made, used, mysql, kept in cases:
                info = dumps / 'normal-400-after.json'
                info.unlink(missing_ok=True)
                (dumps / 'normal-400-after.sql').write_text('-- dump')
                if made:
                    info.write_text(json.dumps({'made': made, 'day': 'd'}))
                self.assert_outputs_after(command, dumps, used, mysql, kept, case)
            # 정보 파일만 남고 덤프 본문이 없거나 비었다
            info.write_text(json.dumps({'made': today, 'day': 'd'}))
            for content in (None, ''):
                body = dumps / 'normal-400-after.sql'
                body.unlink(missing_ok=True)
                if content is not None:
                    body.write_text(content)
                self.assert_outputs_after(argv, dumps, False, None, True, f'본문 {content!r}')

    def assert_outputs_after(self, command, dumps, port_used, mysql, kept, case):
        """실제 preflight를 돌리고, 측정이 시작되면 실패시킨다."""
        with self.outputs() as files, \
                mock.patch.object(bench, 'preflight', PREFLIGHT), \
                mock.patch.object(environment, 'DUMPS', dumps), \
                mock.patch.object(environment, 'require_free_disk'):
            with mock.patch.object(environment, 'port_open', return_value=port_used), \
                    mock.patch.object(environment, 'sql', side_effect=mysql), \
                    mock.patch.dict(bench.MEASUREMENTS, replay=mock.Mock(side_effect=SystemExit('실패'))):
                with self.assertRaises(SystemExit):
                    bench.main(command)
                self.assertEqual([kept, kept], [file.exists() for file in files], case)

    def test_each_command_needs_its_own_dump(self):
        for argv, expected in ((['prepare', 'normal'], None), (['prepare', 'two-day'], None),
                               (['prepare', 'mismatch'], 'normal-400-after'),
                               (['replay', 'two-day'], 'two-day-400-after'),
                               (['create-only', 'normal'], 'normal-400-before'),
                               (['kill-test', 'mismatch'], 'mismatch-400-after'),
                               (['issue-heavy'], 'normal-400-after')):
            argv = argv + ['--rows', '400', '--jar', 'x.jar']
            if argv[0] != 'prepare':
                argv += ['--label', 'l']
            if argv[0] == 'kill-test':
                argv += ['--stage', '4']
            self.assertEqual(expected, bench.required_dump(bench.parser().parse_args(argv)), argv)

    def test_failed_command_leaves_no_old_capture(self):
        with self.outputs() as files, \
                mock.patch.dict(bench.MEASUREMENTS, replay=mock.Mock(side_effect=SystemExit('실패'))):
            with self.assertRaises(SystemExit):
                bench.main(self.ARGS)
            self.assertEqual([False, False], [file.exists() for file in files])

    def test_date_change_leaves_no_capture(self):
        with self.outputs() as files:
            def measured(args, day):
                for file in files:
                    file.write_text('{}')
                day.check.side_effect = SystemExit('날짜')
                return 0

            with mock.patch.dict(bench.MEASUREMENTS, replay=measured), self.assertRaises(SystemExit):
                bench.main(self.ARGS)
            self.assertEqual([False, False], [file.exists() for file in files])

    def test_failed_audit_leaves_no_capture(self):
        with self.outputs() as files, \
                mock.patch.object(environment, 'restore', return_value={'day': 'd', 'fast': False}), \
                mock.patch.object(environment, 'App'), \
                mock.patch.object(environment, 'describe'), \
                mock.patch.object(stages, 'replay', return_value=[]), \
                mock.patch.object(compare, 'audit', return_value=['어긋남']), \
                mock.patch.object(compare, 'save') as save, \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(1, bench.main(self.ARGS))
            save.assert_not_called()
            self.assertEqual([False, False], [file.exists() for file in files])


class LabelTest(unittest.TestCase):
    """이름은 파일 경로가 되므로 삭제·저장보다 먼저 거른다."""

    BAD = ('../x', '/tmp/x', 'a/b', 'a.b', '', 'x' * 65, '한글', 'a\n')

    def test_refuses_path_like_names(self):
        replay = ['replay', 'normal', '--rows', '400', '--jar', 'x.jar', '--label']
        for name in self.BAD:
            for argv in (replay + [name], ['compare', name, 'ok'], ['compare', 'ok', name]):
                with mock.patch.object(environment, 'lock') as lock, \
                        mock.patch.object(bench, 'discard') as discard, \
                        contextlib.redirect_stderr(io.StringIO()):
                    with self.assertRaises(SystemExit, msg=repr(argv)):
                        bench.main(argv)
                    lock.assert_not_called()
                    discard.assert_not_called()

    def test_refuses_unknown_input_name(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            bench.parser().parse_args(['prepare', '../normal', '--rows', '400', '--jar', 'x.jar'])

    def test_accepts_plain_names(self):
        for name in ('base-normal_2', 'A', 'x' * 64):
            args = bench.parser().parse_args(['compare', name, name])
            self.assertEqual(name, args.left)


class LockTest(unittest.TestCase):

    def test_lock_is_per_user_and_exclusive(self):
        self.assertEqual(pathlib.Path.home() / '.cache' / 'paylab-bench' / 'lock', environment.LOCK_FILE)
        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(environment, 'LOCK_FILE', pathlib.Path(tmp, 'a', 'lock')):
            held = environment.lock()
            try:
                with self.assertRaises(SystemExit):
                    environment.lock()
            finally:
                held.close()
            environment.lock().close()

    def test_every_command_but_compare_locks(self):
        commands = [['up'], ['down'], ['prepare', 'normal'], ['replay', 'normal'], ['create-only', 'normal'],
                    ['kill-test', 'normal'], ['issue-heavy']]
        for argv in commands:
            if len(argv) > 1 or argv[0] == 'issue-heavy':
                argv = argv + ['--rows', '400', '--jar', 'x.jar']
                if argv[0] != 'prepare':
                    argv += ['--label', 'l']
                if argv[0] == 'kill-test':
                    argv += ['--stage', '4']
            with mock.patch.object(environment, 'lock', side_effect=SystemExit('잠김')), \
                    mock.patch.object(environment, 'up') as up, mock.patch.object(environment, 'down') as down, \
                    mock.patch.object(bench, 'measurement') as measurement:
                with self.assertRaises(SystemExit, msg=repr(argv)):
                    bench.main(argv)
                for touched in (up, down, measurement):
                    touched.assert_not_called()


class AppTest(unittest.TestCase):

    def test_app_listens_on_loopback_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp, 'x.jar')
            jar.write_bytes(b'jar')
            with mock.patch.object(environment, 'WORK', pathlib.Path(tmp)), \
                    mock.patch.object(environment, 'port_open', return_value=False), \
                    mock.patch.object(environment, 'java', return_value='java'), \
                    mock.patch.object(environment, 'wait_http'), \
                    mock.patch.object(environment.shutil, 'which', return_value=None), \
                    mock.patch.object(environment.subprocess, 'Popen') as popen:
                environment.App(jar).__enter__()
        self.assertIn('--server.address=127.0.0.1', popen.call_args.args[0])


class SeedTest(unittest.TestCase):

    def test_shifted_time_reads_z_suffix(self):
        content = ('h\nmerchantRequestId,occurredAt,amount\n'
                   f'{seed.uid("r", seed.CONFLICT_SEQUENCE)},2026-12-25T00:00:01Z,5\nTRAILER,1,5\n').encode()

        class Old(datetime):
            """Python 3.10 이하처럼 Z를 읽지 못한다."""

            @classmethod
            def fromisoformat(cls, value):
                if value.endswith('Z'):
                    raise ValueError(value)
                return datetime.fromisoformat(value)

        with mock.patch.object(seed, 'datetime', Old):
            self.assertIn(b'2026-12-25T00:00:02Z', seed.with_shifted_time(content))


class CaptureRowsTest(unittest.TestCase):

    def test_null_and_null_string_differ(self):
        output = ('''<?xml version="1.0"?>

<resultset statement="SELECT ..." xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <row>
\t<field name="a" xsi:nil="true" />
\t<field name="b">NULL</field>
\t<field name="c"></field>
\t<field name="d">x\\y\t&lt;&amp;&gt;
z</field>
  </row>
</resultset>
''')
        done = subprocess.CompletedProcess([], 0, output.encode(), b'')
        with mock.patch.object(environment, 'mysql_client', return_value=['mysql']), \
                mock.patch.object(environment.subprocess, 'run', return_value=done):
            self.assertEqual([{'a': None, 'b': 'NULL', 'c': '', 'd': 'x\\y\t<&>\nz'}], compare.rows('SELECT ...'))

    def test_captures_target_and_item_order_within_run(self):
        queries = []

        def fake(order):
            def rows(query):
                queries.append(query)
                if 'COUNT(*)' in query:
                    return [row_counts(settlement_run_target=2, settlement_item=2)]
                for table, alias in (('settlement_run_target t', 't'), ('settlement_item i', 'i')):
                    if f'FROM {table} JOIN settlement_run r' in query:
                        return [{'business_date': 'd', 'revision': '1', 'source_ref': ref} for ref in order]
                return []

            with mock.patch.object(compare, 'rows', rows):
                return {'tables': compare.capture_tables()}

        self.assertEqual([], compare.differences(fake(['1', '2']), fake(['1', '2'])))
        found = compare.differences(fake(['1', '2']), fake(['2', '1']))
        self.assertEqual(4, len(found))
        self.assertIn('[settlement_item] 1: item_order', ' '.join(found))
        self.assertIn('target_order', ' '.join(found))
        for alias in ('t', 'i'):
            self.assertTrue(any(query.endswith(f'ORDER BY {alias}.id') for query in queries), alias)


def row_counts(**counts):
    return {table: str(counts.get(table, 0)) for table in compare.CAPTURED_TABLES}


class CaptureCompletenessTest(unittest.TestCase):
    """행이 조용히 빠지거나 가리키는 행이 없으면 캡처를 만들지 않는다."""

    def capture(self, marker, row, counts):
        def rows(query):
            if 'COUNT(*)' in query:
                return [row_counts(**counts)]
            return [dict(row)] if marker in query else []

        with mock.patch.object(compare, 'rows', rows):
            return compare.capture_tables()

    def test_line_without_acquisition_record_fails(self):
        line = {'source_ref': 's', 'external_acquisition_id': 'e', 'missing_record': '1'}
        with self.assertRaisesRegex(SystemExit, '매입 결과'):
            self.capture('FROM settlement_item_line l', line, {'settlement_item_line': 1})
        line['missing_record'] = '0'
        tables = self.capture('FROM settlement_item_line l', line, {'settlement_item_line': 1})
        self.assertNotIn('missing_record', tables['settlement_item_line']['s/e'])

    def test_target_without_adjustment_fails(self):
        target = {'business_date': 'd', 'revision': '1', 'source_ref': 's', 'missing_adjustment': '1'}
        with self.assertRaisesRegex(SystemExit, '조정'):
            self.capture('FROM settlement_run_target t', target, {'settlement_run_target': 1})

    ITEM = {'business_date': 'd', 'revision': '1', 'source_ref': 's', 'adjustment_ref': 'r1',
            'adjustment_by_id': 'r1', 'missing_adjustment': '0'}

    def test_item_without_adjustment_fails(self):
        with self.assertRaisesRegex(SystemExit, '조정'):
            self.capture('FROM settlement_item i', dict(self.ITEM, adjustment_by_id=None, missing_adjustment='1'),
                         {'settlement_item': 1})

    def test_item_pointing_to_other_adjustment_differs(self):
        def captured(by_id):
            return {'tables': self.capture('FROM settlement_item i', dict(self.ITEM, adjustment_by_id=by_id),
                                           {'settlement_item': 1})}

        found = compare.differences(captured('r1'), captured('r2'))
        self.assertEqual(1, len(found))
        self.assertIn('adjustment_by_id', found[0])

    def test_item_query_follows_adjustment_id(self):
        queries = []
        with mock.patch.object(compare, 'rows', lambda q: queries.append(q) or (
                [row_counts()] if 'COUNT(*)' in q else [])):
            compare.capture_tables()
        item = next(q for q in queries if 'FROM settlement_item i JOIN settlement_run r' in q)
        self.assertIn('LEFT JOIN settlement_adjustment a ON a.id = i.adjustment_id', item)

    def test_fewer_rows_than_table_fails(self):
        with self.assertRaisesRegex(SystemExit, 'settlement_adjustment'):
            self.capture('없는 조회', {}, {'settlement_adjustment': 1})

    def test_line_query_keeps_every_row(self):
        queries = []
        with mock.patch.object(compare, 'rows', lambda q: queries.append(q) or (
                [row_counts()] if 'COUNT(*)' in q else [])):
            compare.capture_tables()
        line = next(q for q in queries if 'FROM settlement_item_line l' in q)
        self.assertIn('LEFT JOIN acquisition_record a', line)
        self.assertNotIn(' JOIN ', line.replace('LEFT JOIN', ''))


class LineLinkAuditTest(unittest.TestCase):
    """마감 행의 원장 연결(해시에 없는 payment_entry_id 포함)."""

    def audit(self, input_name, total, unlinked, matched, b_lines=0, records=0, sent=0, excluded=0, status=0):
        queries = []

        def scalar(query, db='payment_lab'):
            queries.append(query)
            if query == 'SELECT COUNT(*) FROM acquisition_record':
                return str(records)
            if 'submit_count > 0' in query:
                return str(sent)
            if 'l.exclusion IS NOT NULL' in query:
                return str(excluded)
            if "r.status <> 'ACCEPTED'" in query:
                return str(status)
            if 'payment_entry_id IS NULL' in query:
                return str(unlinked)
            if 'JOIN payment_leg g' in query:
                return str(matched)
            if query.endswith("WHERE i.provider = 'B'"):
                return str(b_lines)
            if query.startswith('SELECT COUNT(*) FROM settlement_item_line'):
                return str(total)
            return '0'

        with mock.patch.object(environment, 'sql', return_value=[]), \
                mock.patch.object(environment, 'scalar', scalar):
            return ' / '.join(compare.audit(input_name, 400)), queries

    def test_audit_checks_line_links(self):
        clean, _ = self.audit('normal', 368, 0, 368)
        self.assertNotIn('원장 연결', clean)
        self.assertIn('원장 미연결', self.audit('normal', 368, 1, 368)[0])
        self.assertIn('원장 연결 일치', self.audit('normal', 368, 0, 367)[0])

    def test_mismatch_checks_provider_a_lines(self):
        found, queries = self.audit('mismatch', 184, 0, 183)
        self.assertIn('원장 연결 일치', found)
        linked = [q for q in queries if 'JOIN payment_leg g' in q or 'payment_entry_id IS NULL' in q]
        self.assertEqual(2, len(linked))
        for query in linked:
            self.assertIn("i.provider = 'A'", query)


    def test_normal_records_equal_sent_requests(self):
        self.assertNotIn('전체 매입 결과', self.audit('normal', 368, 0, 368, records=368, sent=368)[0])
        self.assertIn('전체 매입 결과', self.audit('normal', 368, 0, 368, records=369, sent=368)[0])

    def test_linked_status_and_counted_lines(self):
        for input_name, total in (('normal', 368), ('mismatch', 184)):
            clean, _ = self.audit(input_name, total, 0, total)
            self.assertNotIn('제외', clean)
            self.assertNotIn('상태가 다른', clean)
            found, queries = self.audit(input_name, total, 0, total, excluded=1, status=2)
            self.assertIn('제외된 확정 행: 기대 0, 실제 1', found)
            self.assertIn('상태가 다른 확정 행: 기대 0, 실제 2', found)
            added = [q for q in queries if 'l.exclusion IS NOT NULL' in q or "r.status <> 'ACCEPTED'" in q]
            self.assertEqual(2, len(added))
            for query in added:
                self.assertEqual(input_name == 'mismatch', "i.provider = 'A'" in query)

    def test_mismatch_requires_lines_of_a_and_none_of_b(self):
        clean, _ = self.audit('mismatch', 184, 0, 184)
        self.assertNotIn('확정 행 수', clean)
        # 행이 하나도 없으면 연결 검사는 0 == 0으로 지나간다
        self.assertIn('A의 확정 행 수: 기대 184, 실제 0', self.audit('mismatch', 0, 0, 0)[0])
        self.assertIn('B의 확정 행 수: 기대 0, 실제 1', self.audit('mismatch', 184, 0, 184, b_lines=1)[0])


class CancelSeedTest(unittest.TestCase):
    """취소 시드는 V15가 적용된 DB에서만 누적 취소액을 함께 채운다."""

    def seeded(self, column_exists):
        executed = []

        def sql(query, db='payment_lab'):
            executed.append(query)
            if 'information_schema' in query:
                return [['1' if column_exists else '0']]
            return []

        with mock.patch.object(environment, 'sql', sql):
            seed.cancel([1, 2], 100, '2027-01-01')
        return next(query for query in executed if 'UPDATE payment_leg' in query)

    def test_canceled_amount_is_filled_only_when_the_column_exists(self):
        self.assertIn('l.canceled_amount = l.amount', self.seeded(True))
        self.assertNotIn('canceled_amount', self.seeded(False))


class PurchaseLedgerQueryTest(unittest.TestCase):
    """③의 기대 매입 합계는 전액 취소된 Leg만 뺀다. 만든 조회를 작은 원장에 실제로 돌린다."""

    def test_only_fully_canceled_legs_are_left_out(self):
        queries = []
        with mock.patch.object(environment, 'sql', side_effect=lambda query, db='payment_lab': queries.append(query) or []), \
                mock.patch.object(environment, 'scalar', return_value='0'):
            compare.audit('normal', 400)
        query = next(q for q in queries if q.startswith('SELECT a.provider, SUM(e.amount)'))
        database = sqlite3.connect(':memory:')
        database.executescript(
            'CREATE TABLE payment_attempt (id INTEGER, provider TEXT);'
            'CREATE TABLE payment_entry (leg_id INTEGER, attempt_id INTEGER, action TEXT, amount INTEGER);')
        # Leg 1: 취소 없음, 2: 일부 취소, 3: 한 번에 전액, 4: 나눠서 전액
        entries = [(1, 'AUTHORIZE', 1), (2, 'AUTHORIZE', 10), (2, 'CANCEL', 4), (3, 'AUTHORIZE', 100),
                   (3, 'CANCEL', 100), (4, 'AUTHORIZE', 1000), (4, 'CANCEL', 600), (4, 'CANCEL', 400)]
        database.executemany('INSERT INTO payment_attempt VALUES (?, ?)', [(leg, 'A') for leg in range(1, 5)])
        for leg, action, amount in entries:
            database.execute('INSERT INTO payment_entry VALUES (?, ?, ?, ?)', (leg, leg, action, amount))
        self.assertEqual([('A', 11)], database.execute(query).fetchall())
        # V15 전의 jar가 만든 DB에도 돌아야 한다
        self.assertNotIn('canceled_amount', query)


class KillMidwayTest(unittest.TestCase):
    """SIGKILL이 정말 단계 도중이었는지."""

    def confirm(self, stage, job_type, running=1, loading=1, done=1, left=1):
        def sql(query, db='payment_lab'):
            if 'FROM settlement_job_run' in query:
                return [['7', job_type]] * running
            if 'settlement_run_target' in query:
                return [[str(done), str(left)]]
            return []

        def scalar(query, db='payment_lab'):
            self.assertIn('inserted_count + duplicate_count + conflict_count < row_count', query)
            return str(loading)

        with mock.patch.object(environment, 'sql', sql), mock.patch.object(environment, 'scalar', scalar):
            return stages.confirm_killed_midway(stage)

    def test_accepts_midway(self):
        for stage, job_type in ((4, 'IMPORT_ACQUISITIONS'), (5, 'RECONCILE'), (6, 'CLOSE_SETTLEMENT')):
            self.assertEqual('7', self.confirm(stage, job_type))

    def test_refuses_missed_moment(self):
        cases = ((4, 'IMPORT_ACQUISITIONS', {'loading': 0}), (5, 'RECONCILE', {'running': 0}),
                 (5, 'CLOSE_SETTLEMENT', {}), (6, 'CLOSE_SETTLEMENT', {'done': 2, 'left': 0}),
                 (6, 'CLOSE_SETTLEMENT', {'done': 0, 'left': 2}), (6, 'CLOSE_SETTLEMENT', {'done': 0, 'left': 0}))
        for stage, job_type, state in cases:
            with self.assertRaisesRegex(stages.MissedKill, '종료 시점을 놓쳤', msg=(stage, state)):
                self.confirm(stage, job_type, **state)

    def test_single_target_cannot_be_midway(self):
        with self.assertRaises(SystemExit) as raised:
            self.confirm(6, 'CLOSE_SETTLEMENT', done=1, left=0)
        self.assertNotIsInstance(raised.exception, stages.MissedKill)

    def kill_test(self, outcomes):
        args = bench.parser().parse_args(['kill-test', 'normal', '--rows', '400', '--jar', 'x.jar', '--stage', '6',
                                          '--label', 'k'])
        with mock.patch.object(environment, 'restore', return_value={'day': 'd'}) as restore, \
                mock.patch.object(environment, 'jar_sha256', return_value='h'), \
                mock.patch.object(stages, 'kill_test', side_effect=outcomes), \
                mock.patch.object(bench, 'report_audit', return_value=0), \
                mock.patch.object(compare, 'save') as save, \
                contextlib.redirect_stdout(io.StringIO()):
            try:
                return bench.kill_test(args, mock.Mock()), restore.call_count, save.call_count
            except SystemExit:
                return 'exit', restore.call_count, save.call_count

    def test_retries_from_restore_when_missed(self):
        self.assertEqual((0, 3, 1), self.kill_test([stages.MissedKill('놓침'), stages.MissedKill('놓침'), None]))

    def test_gives_up_after_five_attempts(self):
        self.assertEqual(('exit', 5, 0), self.kill_test([stages.MissedKill('놓침')] * 6))

    def test_other_failure_is_not_retried(self):
        self.assertEqual(('exit', 1, 0), self.kill_test([SystemExit('실패')]))


class AuditTest(unittest.TestCase):

    def audit(self, refund_sum, our_net):
        def sql(query, db='payment_lab'):
            if 'SUM(refund_sum)' in query:
                return [['A', str(refund_sum)]]
            if 'SUM(our_net)' in query:
                return [['A', str(our_net)]]
            if 'SUM(purchase_sum)' in query or 'SUM(e.amount)' in query:
                return [['A', '1000']]
            return []

        with mock.patch.object(environment, 'sql', sql), mock.patch.object(environment, 'scalar', return_value='0'):
            return ' / '.join(compare.audit('normal', 400))

    def test_audit_checks_refund_sum_and_our_net(self):
        clean = self.audit(0, 1000)
        self.assertNotIn('환불 합계', clean)
        self.assertNotIn('순매입액', clean)
        self.assertIn('환불 합계', self.audit(5, 1000))
        self.assertIn('순매입액', self.audit(0, 999))


class MeasurementOutputTest(unittest.TestCase):
    """①의 측정(설계 B-2)과 결과 파일."""

    def test_creation_time_is_start_to_first_lease_change(self):
        sampler = stages.Sampler.__new__(stages.Sampler)
        sampler.samples = [(0.0, '-', 0, 0), (0.5, 'a', 0, 0), (1.0, 'a', 0, 0), (1.5, 'b', 0, 1), (2.0, 'c', 0, 1)]
        sampler.stopped = mock.Mock()
        sampler.session = mock.Mock()
        sampler.join = mock.Mock()
        self.assertAlmostEqual(1.5 + 0.5, sampler.finish(0.0, 2.2)['create_sec'])
        # 생성이 첫 유효 표본 전에 끝나면 그 표본이 생성 시간이다. 뒤의 전송 lease 변경을 보지 않는다
        sampler.samples = [(0.0, '-', 0, 0), (0.5, 'a', 0, 1), (1.0, 'b', 0, 1)]
        self.assertAlmostEqual(0.5 + 0.5, sampler.finish(0.0, 1.2)['create_sec'])
        # 요약에 생성 건수가 보이지 않으면 lease가 바뀌어도 비운다
        sampler.samples = [(0.5, 'a', 0, 0), (1.0, 'b', 0, 0)]
        self.assertIsNone(sampler.finish(0.0, 1.2)['create_sec'])

    @contextlib.contextmanager
    def environment(self, unknown=0):
        def measure(name, actions, row_count, day):
            self.measured.append((name, row_count))
            return {'stage': name, 'counts': [{'unknown': unknown}]}

        self.measured = []
        with tempfile.TemporaryDirectory() as tmp, contextlib.ExitStack() as patches, \
                contextlib.redirect_stdout(io.StringIO()):
            results = pathlib.Path(tmp, 'results')
            results.mkdir()

            def patch(target, attribute, *args, **kwargs):
                patches.enter_context(mock.patch.object(target, attribute, *args, **kwargs))

            patch(stages, 'RESULTS', results)
            patch(compare, 'CAPTURES', pathlib.Path(tmp, 'captures'))
            patch(stages, 'measure', side_effect=measure)
            patch(stages, 'unclaimed_entries', side_effect={'A': 190, 'B': 210}.get)
            patch(stages, 'submit_job', return_value=(502, {'code': 'SETTLEMENT_PROVIDER_UNRESPONSIVE'}))
            patch(environment, 'Day', return_value=mock.Mock(business_date='d'))
            patch(environment, 'restore', return_value={'day': 'd'})
            patch(environment, 'describe', return_value={'jar_sha256': 'h'})
            patch(bench, 'preflight')
            for attribute in ('lock', 'App', 'dump', 'discard_dump', 'analyze', 'compose', 'wait_mocks'):
                patch(environment, attribute)
            for attribute in ('reset', 'seed_normal', 'fill_submit'):
                patch(bench.seed, attribute)
            yield results

    PREPARE = ['prepare', 'normal', '--rows', '400', '--jar', 'x.jar']

    def test_prepare_saves_submit_measurement_per_provider(self):
        with self.environment() as results:
            self.assertEqual(0, bench.main(self.PREPARE))
            saved = json.loads((results / 'prepare' / 'normal-400.json').read_text())
        self.assertEqual(['submit-A', 'submit-B'], [stage['stage'] for stage in saved['stages']])
        self.assertEqual({'jar_sha256': 'h'}, saved['env'])
        # 문장 수는 그 결제사의 원장 수로 나눈다
        self.assertEqual([('submit-A', 190), ('submit-B', 210)], self.measured)

    def test_failed_or_fast_prepare_leaves_no_old_result(self):
        for argv, unknown, fails in ((self.PREPARE, 1, True), (self.PREPARE + ['--fast'], 0, False)):
            with self.environment(unknown) as results:
                (results / 'prepare').mkdir()
                (results / 'prepare' / 'normal-400.json').write_text('{}')
                (results / 'prepare-normal-400.json').write_text('label 결과')
                if fails:
                    with self.assertRaises(SystemExit):
                        bench.main(argv)
                else:
                    self.assertEqual(0, bench.main(argv))
                self.assertEqual([], list((results / 'prepare').iterdir()), argv)
                self.assertTrue((results / 'prepare-normal-400.json').exists(), argv)

    def test_create_only_saves_result_and_jar_hash(self):
        with self.environment() as results, mock.patch.object(compare, 'save') as save:
            self.assertEqual(0, bench.main(['create-only', 'normal', '--rows', '400', '--jar', 'x.jar',
                                            '--label', 'c']))
            saved = json.loads((results / 'c.json').read_text())
        self.assertEqual(['submit-A', 'submit-B'], [stage['stage'] for stage in saved['stages']])
        self.assertEqual('h', save.call_args.kwargs['jar_sha256'])
        self.assertEqual([('submit-A', 190), ('submit-B', 210)], self.measured)

    def test_tool_commit_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp, 'x.jar')
            jar.write_bytes(b'jar')
            done = subprocess.CompletedProcess([], 0, 'abc\n', '')
            with mock.patch.object(environment.subprocess, 'run', return_value=done), \
                    mock.patch.object(environment, 'scalar', return_value='9.7'):
                env = environment.describe(jar)
        self.assertEqual('abc', env['tool_commit'])
        self.assertNotIn('repo_commit', env)


class CompareTest(unittest.TestCase):

    def test_compare_shows_both_jar_hashes(self):
        with tempfile.TemporaryDirectory() as tmp:
            captures = pathlib.Path(tmp)
            for name, digest in (('left', 'aaa'), ('right', 'aaa')):
                (captures / f'{name}.json').write_text(json.dumps({'meta': {'jar_sha256': digest}, 'tables': {}}))
            output = io.StringIO()
            with mock.patch.object(compare, 'CAPTURES', captures), contextlib.redirect_stdout(output):
                self.assertEqual(0, bench.main(['compare', 'left', 'right']))
        self.assertIn('jar_sha256: left=aaa right=aaa', output.getvalue().splitlines())

    def test_compare_reports_changed_line_order(self):
        def line(external_id):
            return {'source_ref': 'PAYOUT:A:g', 'external_acquisition_id': external_id}

        def differences(order):
            return compare.differences({'tables': {'settlement_item_line': compare.line_table([line('1'), line('2')])}},
                                       {'tables': {'settlement_item_line': compare.line_table(order)}})

        self.assertEqual([], differences([line('1'), line('2')]))
        found = differences([line('2'), line('1')])
        self.assertEqual(2, len(found))
        self.assertIn('line_order', found[0])

    def test_compare_reports_changed_record_order(self):
        def records(order):
            items = [{'import_file_id': 'file', 'external_acquisition_id': external_id} for external_id in order]
            numbered = compare.number_within(items, 'import_file_id', 'record_order')
            return {'tables': {'acquisition_record': compare.keyed(numbered, lambda r: r['external_acquisition_id'])}}

        self.assertEqual([], compare.differences(records(['1', '2']), records(['1', '2'])))
        found = compare.differences(records(['1', '2']), records(['2', '1']))
        self.assertEqual(2, len(found))
        self.assertIn('record_order', found[0])

    def test_compare_refuses_other_input(self):
        meta = {'input': 'normal', 'rows': 4000, 'day': '2026-12-25'}
        for key, other in (('input', 'two-day'), ('rows', 400), ('day', '2026-12-24')):
            with tempfile.TemporaryDirectory() as tmp:
                captures = pathlib.Path(tmp)
                (captures / 'left.json').write_text(json.dumps({'meta': meta, 'tables': {}}))
                (captures / 'right.json').write_text(json.dumps({'meta': dict(meta, **{key: other}), 'tables': {}}))
                output = io.StringIO()
                with mock.patch.object(compare, 'CAPTURES', captures), contextlib.redirect_stdout(output):
                    code = bench.main(['compare', 'left', 'right'])
            self.assertEqual(1, code, key)
            self.assertIn(key, output.getvalue())
            self.assertNotIn('차이 없음', output.getvalue())

    def test_compare_reports_first_difference(self):
        def capture(amount):
            return {'tables': {'reconciliation_issue': {'ACQUISITION/ENTRY:3/NOT_ACQUIRED': {'actual_amount': amount}}}}

        with tempfile.TemporaryDirectory() as tmp:
            captures = pathlib.Path(tmp)
            (captures / 'left.json').write_text(json.dumps(capture('100')))
            (captures / 'right.json').write_text(json.dumps(capture('101')))
            output = io.StringIO()
            with mock.patch.object(compare, 'CAPTURES', captures), contextlib.redirect_stdout(output):
                code = bench.main(['compare', 'left', 'right'])
        self.assertEqual(1, code)
        self.assertIn('reconciliation_issue', output.getvalue())
        self.assertIn('ACQUISITION/ENTRY:3/NOT_ACQUIRED', output.getvalue())


if __name__ == '__main__':
    unittest.main()
