"""Unit tests for tools/orchestrator/progress.py."""
import contextlib
import io
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import progress


def make_fixture():
    return {
        'version': 2,
        'scope': 'test-scope',
        'corridor_proof': 'none',
        'worker_model': 'qwen4-creejee',
        'tasks': [
            {'id': 'T1', 'phase': 0, 'title': 'First task', 'deps': [], 'status': 'done',
             'note': 'finished', 'receipt': None},
            {'id': 'T2', 'phase': 0, 'title': 'Second task', 'deps': ['T1'], 'status': 'pending',
             'note': None, 'receipt': None},
            {'id': 'T3', 'phase': 1, 'title': 'Blocked task', 'deps': ['T9'], 'status': 'pending',
             'note': None, 'receipt': None},
            {'id': 'T4', 'phase': 1, 'title': 'In progress task', 'deps': [], 'status': 'in_progress',
             'note': None, 'receipt': None},
        ],
    }


class ProgressTests(unittest.TestCase):
    def setUp(self):
        self.tempdir = tempfile.TemporaryDirectory()
        self.path = Path(self.tempdir.name) / 'PROGRESS.json'
        with open(self.path, 'w', encoding='utf-8') as stream:
            json.dump(make_fixture(), stream, indent=2)

    def tearDown(self):
        self.tempdir.cleanup()

    def run_main(self, argv):
        out = io.StringIO()
        code = 0
        old_argv = sys.argv
        sys.argv = ['progress.py'] + argv
        try:
            with contextlib.redirect_stdout(out):
                progress.main()
        except SystemExit as exit_error:
            code = exit_error.code if isinstance(exit_error.code, int) else 1
        finally:
            sys.argv = old_argv
        return code, out.getvalue()

    def test_status_prints_phase_counts_and_ready_tasks(self):
        code, output = self.run_main(['status', '--file', str(self.path)])
        self.assertEqual(code, 0)
        self.assertIn('Phase 0: 1/2 done (50.0%)', output)
        self.assertIn('Phase 1: 0/2 done (0.0%)', output)
        self.assertIn('T4 [in_progress] In progress task', output)
        self.assertIn('T2 Second task', output)
        self.assertNotIn('T3 Blocked task', output.split('Next ready tasks')[1])
        output.encode('ascii')  # must stay ASCII-safe for Windows consoles

    def test_next_lists_only_unblocked_pending_tasks(self):
        code, output = self.run_main(['next', '--file', str(self.path)])
        self.assertEqual(code, 0)
        self.assertIn('T2 - Second task', output)
        self.assertNotIn('T3 - Blocked task', output)

    def test_next_reports_when_nothing_is_unblocked(self):
        data = make_fixture()
        for task in data['tasks']:
            task['status'] = 'done' if task['id'] != 'T3' else 'pending'
        with open(self.path, 'w', encoding='utf-8') as stream:
            json.dump(data, stream, indent=2)
        code, output = self.run_main(['next', '--file', str(self.path)])
        self.assertEqual(code, 0)
        self.assertIn('No unblocked pending tasks.', output)

    def test_set_updates_status_note_and_receipt_atomically(self):
        code, output = self.run_main(['set', 'T2', 'done', '--note', 'all checks passed',
                                      '--receipt', 'receipts/T2.json', '--file', str(self.path)])
        self.assertEqual(code, 0)
        self.assertIn('Updated T2: status=done', output)
        with open(self.path, encoding='utf-8') as stream:
            data = json.load(stream)
        task = progress.task_by_id(data, 'T2')
        self.assertEqual(task['status'], 'done')
        self.assertEqual(task['note'], 'all checks passed')
        self.assertEqual(task['receipt'], 'receipts/T2.json')
        untouched = progress.task_by_id(data, 'T1')
        self.assertEqual(untouched['status'], 'done')
        with open(self.path, encoding='utf-8') as stream:
            raw = stream.read()
        self.assertIn('\n  "tasks"', raw)  # indent=2 formatting preserved

    def test_set_rejects_unknown_task_id(self):
        code, output = self.run_main(['set', 'T99', 'done', '--file', str(self.path)])
        self.assertEqual(code, 2)
        self.assertIn('ERROR: Unknown task id: T99', output)

    def test_set_rejects_invalid_status(self):
        code, _ = self.run_main(['set', 'T1', 'weird-status', '--file', str(self.path)])
        self.assertEqual(code, 2)


if __name__ == '__main__':
    unittest.main()