import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from run_worker import build_hermes_cmd, _git_exe, run_worker

_REAL_RUN = subprocess.run


def git(repo, *args):
    _REAL_RUN([_git_exe()] + list(args), cwd=repo, check=True, capture_output=True)


class RunWorkerTests(unittest.TestCase):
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

    def tearDown(self):
        self._tmp.cleanup()
        self._spec_tmp.cleanup()

    def test_build_hermes_cmd(self):
        cmd = build_hermes_cmd(self.spec, self.repo, 'qwen4-creejee', 40, 900)
        expected = [
            'hermes', 'chat',
            '--query-file', str(self.spec.resolve()),
            '--oneshot',
            '-m', 'qwen4-creejee',
            '--in', str(self.repo.resolve()),
            '--yolo',
            '--max-turns', '40',
            '--run-budget', '900',
            '--no-restore-cwd',
        ]
        self.assertEqual(cmd, expected)

    def test_build_hermes_cmd_with_skills(self):
        cmd = build_hermes_cmd(self.spec, self.repo, 'qwen4-creejee', 40, 900, skills='eurorig-worker,caveman')
        self.assertIn('-s', cmd)
        self.assertEqual(cmd[cmd.index('-s') + 1], 'eurorig-worker,caveman')

    def test_dirty_tree_rejected_and_tasks_ignored(self):
        (self.repo / 'tracked.txt').write_text('modified', encoding='utf-8')
        code, receipt = run_worker(str(self.spec), str(self.repo))
        self.assertEqual(code, 2)
        self.assertIsNone(receipt)

        (self.repo / 'tracked.txt').write_text('original', encoding='utf-8')
        tasks_dir = self.repo / 'tasks'
        tasks_dir.mkdir(parents=True, exist_ok=True)
        (tasks_dir / 'notes.md').write_text('x', encoding='utf-8')
        orch_dir = self.repo / '.orchestrator'
        orch_dir.mkdir(parents=True, exist_ok=True)
        (orch_dir / 'state.json').write_text('{}', encoding='utf-8')
        code, receipt = run_worker(str(self.spec), str(self.repo), dry_run=True)
        self.assertEqual(code, 0)

    def test_dry_run_succeeds_without_receipt(self):
        code, receipt = run_worker(str(self.spec), str(self.repo), dry_run=True)
        self.assertEqual(code, 0)
        self.assertIsNone(receipt)
        self.assertFalse((self.repo / '.orchestrator' / 'receipts').exists())

    def test_success_writes_receipt_and_runs_verify(self):
        def fake_run(cmd, *args, **kwargs):
            if isinstance(cmd, list) and cmd and cmd[0] == 'hermes':
                return subprocess.CompletedProcess(cmd, 0, stdout='mocked hermes output', stderr='')
            return _REAL_RUN(cmd, *args, **kwargs)

        with patch('subprocess.run', side_effect=fake_run):
            code, receipt = run_worker(str(self.spec), str(self.repo), verify="python -c \"print('ok')\"")
        self.assertEqual(code, 0)
        self.assertIsNotNone(receipt)
        required_keys = {'spec', 'model', 'started_at', 'duration_sec', 'head_before',
                         'hermes_exit_code', 'verify_cmd', 'verify_exit_code', 'passed',
                         'rolled_back', 'diff_stat', 'changed_files', 'verify_tail',
                         'log_path', 'receipt_path'}
        self.assertTrue(required_keys.issubset(receipt.keys()))
        self.assertTrue(receipt['passed'])

    def test_rollback_on_fail_restores_repo(self):
        def fake_run(cmd, *args, **kwargs):
            if isinstance(cmd, list) and cmd and cmd[0] == 'hermes':
                (self.repo / 'tracked.txt').write_text('modified', encoding='utf-8')
                (self.repo / 'new_untracked.txt').write_text('junk', encoding='utf-8')
                return subprocess.CompletedProcess(cmd, 0, stdout='mocked hermes output', stderr='')
            return _REAL_RUN(cmd, *args, **kwargs)

        tasks_dir = self.repo / 'tasks'
        tasks_dir.mkdir(parents=True, exist_ok=True)
        (tasks_dir / 'keep.md').write_text('keep me', encoding='utf-8')

        with patch('subprocess.run', side_effect=fake_run):
            code, receipt = run_worker(str(self.spec), str(self.repo),
                                       verify="python -c \"import sys; sys.exit(1)\"",
                                       rollback_on_fail=True)
        self.assertEqual(code, 1)
        self.assertFalse(receipt['passed'])
        self.assertTrue(receipt['rolled_back'])
        self.assertEqual((self.repo / 'tracked.txt').read_text(encoding='utf-8'), 'original')
        self.assertFalse((self.repo / 'new_untracked.txt').exists())
        self.assertTrue((tasks_dir / 'keep.md').exists())
        self.assertTrue(Path(receipt['receipt_path']).exists())


if __name__ == '__main__':
    unittest.main()