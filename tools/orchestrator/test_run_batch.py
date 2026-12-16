import json
import subprocess
import tempfile
import unittest
from pathlib import Path

from run_batch import run_batch, load_batch, write_retry_spec, commit_task
from run_worker import _git_exe


def git(repo, *args):
    subprocess.run([_git_exe()] + list(args), cwd=repo, check=True, capture_output=True)


class RunBatchTests(unittest.TestCase):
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
        (self.spec_dir / 'T2.md').write_text('# Task T2\nDo another thing.\n', encoding='utf-8')

        self.progress = self.repo / 'PROGRESS.json'
        self.progress.write_text(json.dumps({
            'version': 2,
            'scope': 'test',
            'tasks': [
                {'id': 'T1', 'phase': 0, 'title': 'Task One', 'deps': [], 'status': 'pending', 'note': None, 'receipt': None},
                {'id': 'T2', 'phase': 0, 'title': 'Task Two', 'deps': [], 'status': 'pending', 'note': None, 'receipt': None},
            ],
        }), encoding='utf-8')

    def tearDown(self):
        self._tmp.cleanup()
        self._spec_tmp.cleanup()

    def _batch(self, tasks):
        return {
            'name': 'test-batch',
            'model': 'qwen4-creejee',
            'default_skills': None,
            'max_retries': 1,
            'auto_commit': True,
            'tasks': tasks,
        }

    def _write_batch(self, batch):
        path = Path(self._spec_tmp.name) / 'batch.json'
        with open(path, 'w', encoding='utf-8') as stream:
            json.dump(batch, stream)
        return str(path)

    def test_dry_run_validates_specs(self):
        batch = self._batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'x'},
            {'id': 'T2', 'spec': str(self.spec_dir / 'NOPE.md'), 'verify': 'true', 'commit_message': 'y'},
        ])
        code, summary = run_batch(self._write_batch(batch), str(self.repo), dry_run=True)
        self.assertNotEqual(code, 0)

    def test_dry_run_ok_when_specs_exist(self):
        batch = self._batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'x'},
        ])
        code, summary = run_batch(self._write_batch(batch), str(self.repo), dry_run=True)
        self.assertEqual(code, 0)

    def test_batch_all_pass_and_auto_commits(self):
        calls = []

        def fake_worker(**kwargs):
            calls.append(kwargs)
            stem = Path(kwargs['spec_path']).stem
            (self.repo / ('result_' + stem + '.txt')).write_text('done', encoding='utf-8')
            return (0, {'receipt_path': 'receipt.json', 'verify_tail': '', 'diff_stat': ''})

        batch = self._batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'T1 commit'},
            {'id': 'T2', 'spec': str(self.spec_dir / 'T2.md'), 'verify': 'true', 'commit_message': 'T2 commit'},
        ])
        code, summary = run_batch(self._write_batch(batch), str(self.repo), worker_fn=fake_worker)
        self.assertEqual(code, 0)
        self.assertEqual(len(calls), 2)

        log = subprocess.run([_git_exe(), 'log', '--oneline'], cwd=self.repo, capture_output=True, text=True).stdout
        self.assertIn('T1 commit', log)
        self.assertIn('T2 commit', log)

        data = json.loads(self.progress.read_text(encoding='utf-8'))
        statuses = {task['id']: task['status'] for task in data['tasks']}
        self.assertEqual(statuses, {'T1': 'done', 'T2': 'done'})

        receipts_dir = self.repo / '.orchestrator' / 'receipts'
        summaries = list(receipts_dir.glob('*_batch_test-batch.json'))
        self.assertTrue(summaries)

    def test_retry_succeeds_on_second_attempt(self):
        calls = []

        def fake_worker(**kwargs):
            calls.append(kwargs)
            stem = Path(kwargs['spec_path']).stem
            (self.repo / ('result_' + stem + '.txt')).write_text('done', encoding='utf-8')
            if len(calls) == 1:
                return (1, {'receipt_path': 'r1.json', 'verify_tail': 'FAIL: tests broken',
                            'diff_stat': ' tracked.txt | 2 +-'})
            return (0, {'receipt_path': 'r2.json', 'verify_tail': '', 'diff_stat': ''})

        batch = self._batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'T1 commit'},
        ])
        code, summary = run_batch(self._write_batch(batch), str(self.repo), worker_fn=fake_worker)
        self.assertEqual(code, 0)
        self.assertEqual(len(calls), 2)
        self.assertTrue(calls[1]['allow_dirty'])

        retries_dir = self.repo / '.orchestrator' / 'retries'
        retry_files = list(retries_dir.glob('T1_retry_*.md'))
        self.assertTrue(retry_files)
        content = retry_files[0].read_text(encoding='utf-8')
        self.assertIn('FAIL: tests broken', content)

        log = subprocess.run([_git_exe(), 'log', '--oneline'], cwd=self.repo, capture_output=True, text=True).stdout
        self.assertIn('T1 commit', log)

    def test_stops_on_unrecoverable_failure(self):
        calls = []

        def fake_worker(**kwargs):
            calls.append(kwargs)
            return (1, {'receipt_path': 'r.json', 'verify_tail': 'FAIL', 'diff_stat': ''})

        batch = self._batch([
            {'id': 'T1', 'spec': str(self.spec_dir / 'T1.md'), 'verify': 'true', 'commit_message': 'T1 commit'},
            {'id': 'T2', 'spec': str(self.spec_dir / 'T2.md'), 'verify': 'true', 'commit_message': 'T2 commit'},
        ])
        code, summary = run_batch(self._write_batch(batch), str(self.repo), worker_fn=fake_worker)
        self.assertEqual(code, 1)
        # Only T1 was attempted (attempt 0 + retry); T2 never ran.
        self.assertEqual(len(calls), 2)

        data = json.loads(self.progress.read_text(encoding='utf-8'))
        statuses = {task['id']: task['status'] for task in data['tasks']}
        self.assertEqual(statuses['T1'], 'blocked')
        self.assertEqual(statuses['T2'], 'pending')


if __name__ == '__main__':
    unittest.main()