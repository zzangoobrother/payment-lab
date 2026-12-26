"""측정 도구의 순수 함수 단위 테스트. Docker 없이 돈다: cd bench/settlement && python3 -m unittest -v"""
import contextlib
import io
import json
import pathlib
import subprocess
import tempfile
import unittest
from datetime import datetime
from unittest import mock

import bench
import compare
import environment
import stages


def kst(hour, minute):
    return datetime(2026, 12, 26, hour, minute, tzinfo=environment.KST)


class TimeRuleTest(unittest.TestCase):

    def test_refuses_near_midnight(self):
        self.assertTrue(environment.can_start(kst(20, 59)))
        self.assertFalse(environment.can_start(kst(21, 1)))

    def test_dump_is_bound_to_its_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            dumps = pathlib.Path(tmp)
            (dumps / 'normal-10-after.sql').write_text('')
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
                    mock.patch.object(environment, 'Day'):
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
        sampler.samples = [(0.0, '-', 0), (0.5, 'a', 0), (1.0, 'a', 0), (1.5, 'b', 0), (2.0, 'c', 0)]
        sampler.stopped = mock.Mock()
        sampler.session = mock.Mock()
        sampler.join = mock.Mock()
        self.assertAlmostEqual(1.5 + 0.5, sampler.finish(0.0, 2.2)['create_sec'])
        sampler.samples = [(0.5, 'a', 0)]
        self.assertIsNone(sampler.finish(0.0, 1.0)['create_sec'])

    @contextlib.contextmanager
    def environment(self, unknown=0):
        with tempfile.TemporaryDirectory() as tmp:
            results = pathlib.Path(tmp, 'results')
            results.mkdir()

            def measure(name, actions, row_count, day):
                return {'stage': name, 'counts': [{'unknown': unknown}]}

            with mock.patch.object(stages, 'RESULTS', results), \
                    mock.patch.object(compare, 'CAPTURES', pathlib.Path(tmp, 'captures')), \
                    mock.patch.object(stages, 'measure', side_effect=measure), \
                    mock.patch.object(stages, 'submit_job', return_value=(502, {
                        'code': 'SETTLEMENT_PROVIDER_UNRESPONSIVE'})), \
                    mock.patch.object(environment, 'lock'), \
                    mock.patch.object(environment, 'Day', return_value=mock.Mock(business_date='d')), \
                    mock.patch.object(environment, 'App'), mock.patch.object(environment, 'dump'), \
                    mock.patch.object(environment, 'discard_dump'), mock.patch.object(environment, 'analyze'), \
                    mock.patch.object(environment, 'compose'), mock.patch.object(environment, 'wait_mocks'), \
                    mock.patch.object(environment, 'restore', return_value={'day': 'd'}), \
                    mock.patch.object(environment, 'describe', return_value={'jar_sha256': 'h'}), \
                    mock.patch.object(bench.seed, 'reset'), mock.patch.object(bench.seed, 'seed_normal'), \
                    mock.patch.object(bench.seed, 'fill_submit'), \
                    contextlib.redirect_stdout(io.StringIO()):
                yield results

    PREPARE = ['prepare', 'normal', '--rows', '400', '--jar', 'x.jar']

    def test_prepare_saves_submit_measurement_per_provider(self):
        with self.environment() as results:
            self.assertEqual(0, bench.main(self.PREPARE))
            saved = json.loads((results / 'prepare-normal-400.json').read_text())
        self.assertEqual(['submit-A', 'submit-B'], [stage['stage'] for stage in saved['stages']])
        self.assertEqual({'jar_sha256': 'h'}, saved['env'])

    def test_failed_or_fast_prepare_leaves_no_old_result(self):
        for argv, unknown, fails in ((self.PREPARE, 1, True), (self.PREPARE + ['--fast'], 0, False)):
            with self.environment(unknown) as results:
                (results / 'prepare-normal-400.json').write_text('{}')
                if fails:
                    with self.assertRaises(SystemExit):
                        bench.main(argv)
                else:
                    self.assertEqual(0, bench.main(argv))
                self.assertEqual([], list(results.iterdir()), argv)

    def test_create_only_saves_result_and_jar_hash(self):
        with self.environment() as results, mock.patch.object(compare, 'save') as save:
            self.assertEqual(0, bench.main(['create-only', 'normal', '--rows', '400', '--jar', 'x.jar',
                                            '--label', 'c']))
            saved = json.loads((results / 'c.json').read_text())
        self.assertEqual(['submit-A', 'submit-B'], [stage['stage'] for stage in saved['stages']])
        self.assertEqual('h', save.call_args.kwargs['jar_sha256'])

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
