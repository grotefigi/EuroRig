"""Unit tests for orchestrator v2: graphify context, review verdict parsing, device verify, parallel worktrees."""
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

_ORCH_DIR = str(Path(__file__).resolve().parent)
if _ORCH_DIR not in sys.path:
    sys.path.insert(0, _ORCH_DIR)

from graphify_context import build_graphify_context, refresh_graph_ast
from run_batch import run_batch
from run_worker import parse_review_verdict, run_worker, _git_exe

_REAL_RUN = subprocess.run


def git(repo, *args):
    _REAL_RUN([_git_exe()] + list(args), cwd=repo, check=True, capture_output=True)


class GraphifyContextTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.graph_path = Path(self._tmp.name) / 'graph.json'
        data = {
            'nodes': [
                {'id': 'n1', 'label': 'RegionStore', 'source_file': 'tools/europe/schema.py', 'source_location': '42'},
                {'id': 'n2', 'label': 'build_europe', 'source_file': 'tools/europe/build_europe.py', 'source_location': '10'},
            ],
            'links': [{'source': 'n1', 'target': 'n2', 'relation': 'calls'}],
        }
        self.graph_path.write_text(json.dumps(data), encoding='utf-8')

    def tearDown(self):
        self._tmp.cleanup()

    def test_matches_symbols_and_files(self):
        spec = 'Refactor `RegionStore` in tools/europe/schema.py and build_europe.py.'
        out = build_graphify_context(spec, str(self.graph_path))
        self.assertIn('## Graphify Pre-Loaded Map', out)
        self.assertIn('RegionStore', out)
        self.assertIn('schema.py:42', out)
        self.assertIn('calls -> build_europe', out)

    def test_returns_empty_when_graph_missing(self):
        out = build_graphify_context('any spec text', str(Path(self._tmp.name) / 'nope.json'))
        self.assertEqual(out, '')

    def test_returns_empty_when_no_matches(self):
        out = build_graphify_context('Nothing relevant here at all.', str(self.graph_path))
        self.assertEqual(out, '')


class ParseReviewVerdictTests(unittest.TestCase):
    def test_approve(self):
        ok, findings = parse_review_verdict('VERDICT: APPROVE\nThe diff looks clean.')
        self.assertTrue(ok)
        self.assertEqual(findings, '')

    def test_block_with_findings(self):
        ok, findings = parse_review_verdict('VERDICT: BLOCK\n- Missing null check in run_batch.py line 42\n- Off-by-one in slice')
        self.assertFalse(ok)
        self.assertIn('Missing null check', findings)
        self.assertIn('Off-by-one', findings)

    def test_empty_output_approves(self):
        ok, _ = parse_review_verdict('')
        self.assertTrue(ok)

    def test_malformed_output_approves(self):
        ok, _ = parse_review_verdict('The reviewer crashed with a traceback.')
        self.assertTrue(ok)


class RunWorkerDeviceVerifyTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self._tmp.name)
        git(self.repo, 'init')
        (self.repo / 'tracked.txt').write_text('original', encoding='utf-8')
        git(self.repo, 'add', '.')
        git(self.repo, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-m', 'init')
        self._spec_tmp = tempfile.TemporaryDirectory()
        self.spec = Path(self._spec_tmp.name) / 'spec.md'
        self.spec.write_text('# Task\nDo the thing.\n', encoding='utf-8')
        self.pass_py = Path(self._spec_tmp.name) / 'pass.py'
        self.pass_py.write_text("print('verify ok')\n", encoding='utf-8')
        self.fail_py = Path(self._spec_tmp.name) / 'fail.py'
        self.fail_py.write_text("print('ANDROID STACKTRACE: instrument failure at MainActivity.onCreate')\nimport sys\nsys.exit(1)\n", encoding='utf-8')

    def tearDown(self):
        self._tmp.cleanup()
        self._spec_tmp.cleanup()

    def test_device_verify_failure_fails_worker_and_feeds_tail(self):
        def fake_run(cmd, *args, **kwargs):
            if isinstance(cmd, list) and cmd and cmd[0] == 'hermes':
                return subprocess.CompletedProcess(cmd, 0, stdout='mocked hermes output', stderr='')
            return _REAL_RUN(cmd, *args, **kwargs)

        with patch('subprocess.run', side_effect=fake_run):
            code, receipt = run_worker(str(self.spec), str(self.repo),
                                       verify=f'"{sys.executable}" "{self.pass_py}"',
                                       device_verify=f'"{sys.executable}" "{self.fail_py}"')
        self.assertEqual(code, 1)
        self.assertIsNotNone(receipt)
        self.assertFalse(receipt['passed'])
        self.assertEqual(receipt['device_verify_exit_code'], 1)
        self.assertIn('ANDROID STACKTRACE', receipt['verify_tail'])


class RunBatchParallelTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self._tmp.name)
        git(self.repo, 'init')
        (self.repo / 'tracked.txt').write_text('original', encoding='utf-8')
        git(self.repo, 'add', '.')
        git(self.repo, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-m', 'init')
        self._spec_tmp = tempfile.TemporaryDirectory()
        self.spec_dir = Path(self._spec_tmp.name)
        (self.spec_dir / 'T1.md').write_text('# Task T1\nDo thing one.\n', encoding='utf-8')
        (self.spec_dir / 'T2.md').write_text('# Task T2\nDo thing two.\n', encoding='utf-8')
        self.progress = self.repo / 'PROGRESS.json'
        self.progress.write_text(json.dumps({
            'version': 2, 'scope': 'test',
            'tasks': [
                {'id': 'T1', 'phase': 0, 'title': 'One', 'deps': [], 'status': 'pending', 'note': None, 'receipt': None},
                {'id': 'T2', 'phase': 0, 'title': 'Two', 'deps': [], 'status': 'pending', 'note': None, 'receipt': None},
            ],
        }), encoding='utf-8')

    def tearDown(self):
        self._tmp.cleanup()
        self._spec_tmp.cleanup()

    def _write_batch(self, tasks):
        batch = {'name': 'par-batch', 'model': 'qwen4-creejee', 'auto_commit': True, 'tasks': tasks}
        path = Path(self._spec_tmp.name) / 'batch.json'
        path.write_text(json.dumps(batch), encoding='utf-8')
        return str(path)

    def test_parallel_group_runs_in_worktrees_and_cherry_picks(self):
        calls = []

        def fake_worker(**kwargs):
            calls.append(kwargs)
            stem = Path(kwargs['spec_path']).stem
            (Path(kwargs['repo_path']) / ('result_' + stem + '.txt')).write_text('done', encoding='utf-8')
            return (0, {'receipt_path': 'r.json', 'verify_tail': '', 'diff_stat': ''})

        batch_path = self._write_batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'T1 commit', 'parallel_group': 'g1'},
            {'id': 'T2', 'spec': str(self.spec_dir / 'T2.md'), 'verify': 'true', 'commit_message': 'T2 commit', 'parallel_group': 'g1'},
        ])
        code, summary = run_batch(batch_path, str(self.repo), worker_fn=fake_worker)
        self.assertEqual(code, 0)
        self.assertEqual(len(calls), 2)
        for kwargs in calls:
            normalized = kwargs['repo_path'].replace('\\', '/')
            self.assertIn('.orchestrator/worktrees', normalized)

        log = subprocess.run([_git_exe(), 'log', '--oneline'], cwd=self.repo, capture_output=True, text=True).stdout
        self.assertIn('T1 commit', log)
        self.assertIn('T2 commit', log)
        # exactly one commit per task landed on main (no duplicate re-commits)
        self.assertEqual(log.count('T1 commit'), 1)
        self.assertEqual(log.count('T2 commit'), 1)
        for entry in summary['tasks']:
            self.assertTrue(entry['commit'], 'summary must carry the cherry-picked commit sha')

        worktrees_dir = self.repo / '.orchestrator' / 'worktrees'
        remaining = list(worktrees_dir.iterdir()) if worktrees_dir.exists() else []
        self.assertEqual(remaining, [])


class RunBatchLocalReviewRetryTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self._tmp.name)
        git(self.repo, 'init')
        (self.repo / 'tracked.txt').write_text('original', encoding='utf-8')
        git(self.repo, 'add', '.')
        git(self.repo, '-c', 'user.name=Test', '-c', 'user.email=test@example.com', 'commit', '-m', 'init')
        self._spec_tmp = tempfile.TemporaryDirectory()
        self.spec_dir = Path(self._spec_tmp.name)
        (self.spec_dir / 'T1.md').write_text('# Task T1\nDo the thing.\n', encoding='utf-8')
        self.progress = self.repo / 'PROGRESS.json'
        self.progress.write_text(json.dumps({
            'version': 2, 'scope': 'test',
            'tasks': [{'id': 'T1', 'phase': 0, 'title': 'One', 'deps': [], 'status': 'pending', 'note': None, 'receipt': None}],
        }), encoding='utf-8')

    def tearDown(self):
        self._tmp.cleanup()
        self._spec_tmp.cleanup()

    def test_review_block_triggers_retry_then_commit(self):
        calls = []

        def fake_worker(**kwargs):
            calls.append(kwargs)
            if len(calls) == 1:
                return (1, {'receipt_path': 'r1.json',
                            'verify_tail': 'VERDICT: BLOCK\n- Missing null check in run_batch.py line 42',
                            'diff_stat': ''})
            stem = Path(kwargs['spec_path']).stem
            (self.repo / ('result_' + stem + '.txt')).write_text('done', encoding='utf-8')
            return (0, {'receipt_path': 'r2.json', 'verify_tail': '', 'diff_stat': ''})

        batch = {
            'name': 'review-batch', 'model': 'qwen4-creejee', 'auto_commit': True, 'max_retries': 1,
            'tasks': [{'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true',
                        'commit_message': 'T1 commit', 'local_review': True}],
        }
        batch_path = Path(self._spec_tmp.name) / 'batch.json'
        batch_path.write_text(json.dumps(batch), encoding='utf-8')

        code, summary = run_batch(str(batch_path), str(self.repo), worker_fn=fake_worker)
        self.assertEqual(code, 0)
        self.assertEqual(len(calls), 2)
        self.assertTrue(calls[1]['allow_dirty'])

        retries_dir = self.repo / '.orchestrator' / 'retries'
        retry_files = list(retries_dir.glob('T1_retry_*.md'))
        self.assertTrue(retry_files)
        self.assertIn('Missing null check', retry_files[0].read_text(encoding='utf-8'))

        log = subprocess.run([_git_exe(), 'log', '--oneline'], cwd=self.repo, capture_output=True, text=True).stdout
        self.assertIn('T1 commit', log)


class RefreshGraphTests(unittest.TestCase):
    def test_refresh_returns_false_when_graphify_unavailable(self):
        with patch('subprocess.run', side_effect=OSError('graphify not found')):
            self.assertFalse(refresh_graph_ast('D:/AI/EuroRig'))

    def test_refresh_returns_true_on_success(self):
        with patch('subprocess.run', return_value=subprocess.CompletedProcess([], 0, stdout='ok', stderr='')):
            self.assertTrue(refresh_graph_ast('D:/AI/EuroRig'))


if __name__ == '__main__':
    unittest.main()