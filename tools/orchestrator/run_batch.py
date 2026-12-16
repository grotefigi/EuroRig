"""Local batch supervisor: run a JSON manifest of worker tasks sequentially through hermes chat --oneshot."""
import argparse
import json
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import run_worker


def load_batch(path):
    with open(path, encoding='utf-8') as stream:
        data = json.load(stream)
    name = data.get('name')
    tasks = data.get('tasks')
    if not isinstance(name, str) or not name:
        raise ValueError('Batch manifest missing "name"')
    if not isinstance(tasks, list) or not tasks:
        raise ValueError('Batch manifest must have a non-empty "tasks" list')
    for task in tasks:
        for field in ('id', 'spec', 'verify', 'commit_message'):
            value = task.get(field)
            if not isinstance(value, str) or not value:
                raise ValueError('Task missing required field "' + field + '"')
    data.setdefault('max_retries', 1)
    data.setdefault('auto_commit', False)
    return data


def write_retry_spec(orig_spec, verify_cmd, verify_tail, diff_stat, out_dir, task_id, attempt):
    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / (task_id + '_retry_' + str(attempt) + '.md')
    parts = [
        '# Retry ' + str(attempt) + ' for ' + task_id,
        '',
        'The previous attempt failed verification. Fix the failure in the current working tree.',
        'Do NOT discard valid work already present; repair only what is broken and make verification pass.',
        '',
        '## Failing Verification Command',
        '```',
        verify_cmd,
        '```',
        '',
        '## Last 30 Lines of Verification Output',
        '```',
        verify_tail or '(no output captured)',
        '```',
        '',
        '## Current Diff Stat',
        '```',
        diff_stat or '(empty diff)',
        '```',
        '',
        '## Original Spec',
        orig_spec.read_text(encoding='utf-8', errors='replace'),
    ]
    path.write_text('\n'.join(parts), encoding='utf-8')
    return path


def commit_task(repo, message):
    git = run_worker._git_exe()
    subprocess.run([git, 'add', '-A'], cwd=repo, capture_output=True, text=True)
    staged = subprocess.run([git, 'diff', '--cached', '--quiet'], cwd=repo, capture_output=True, text=True)
    if staged.returncode != 0:
        result = subprocess.run([git, 'commit', '-m', message], cwd=repo, capture_output=True, text=True)
        if result.returncode != 0:
            subprocess.run([git, '-c', 'user.name=EuroRig Orchestrator',
                            '-c', 'user.email=orchestrator@euro-rig.local',
                            'commit', '-m', message], cwd=repo, capture_output=True, text=True)
    return subprocess.run([git, 'rev-parse', '--short', 'HEAD'], cwd=repo,
                          capture_output=True, text=True).stdout.strip()


def update_progress(progress_file, task_id, status, note, receipt=None):
    progress_file = Path(progress_file)
    if not progress_file.is_file():
        return
    cmd = [sys.executable, str(Path(__file__).resolve().parent / 'progress.py'), 'set', task_id, status]
    if note:
        cmd += ['--note', note]
    if receipt:
        cmd += ['--receipt', receipt]
    cmd += ['--file', str(progress_file)]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        print('WARNING: progress update failed for ' + task_id + ': ' + detail[:200])


def run_batch(batch_path, repo_path, progress_path=None, dry_run=False, worker_fn=None):
    if worker_fn is None:
        worker_fn = run_worker.run_worker
    batch = load_batch(Path(batch_path))
    repo = Path(repo_path)
    if not (repo / '.git').exists():
        print('ERROR: not a git repository: ' + str(repo))
        return (2, {})

    def _resolve_spec(raw):
        p = Path(raw)
        return p if p.is_absolute() else (repo / p)

    tasks = batch['tasks']
    missing = [task['id'] for task in tasks if not _resolve_spec(task['spec']).is_file()]
    if missing:
        print('ERROR: missing spec files for tasks: ' + ', '.join(missing))
        return (2, {})

    if dry_run:
        print('DRY RUN plan:')
        for task in tasks:
            skills = task.get('skills') or batch.get('default_skills')
            print('  ' + task['id'] + ': spec=' + task['spec'] + ', verify=' + task['verify'] +
                  ', skills=' + str(skills))
        return (0, {'name': batch['name'], 'dry_run': True, 'tasks': []})

    model = batch.get('model', 'qwen4-creejee')
    max_retries = batch.get('max_retries', 1)
    auto_commit = bool(batch.get('auto_commit', False))
    progress_file = Path(progress_path) if progress_path else repo / 'PROGRESS.json'
    receipts_dir = repo / '.orchestrator' / 'receipts'
    retries_dir = repo / '.orchestrator' / 'retries'

    summary = {'name': batch['name'], 'model': model, 'tasks': [],
               'started_at': datetime.now(timezone.utc).isoformat()}

    for task in tasks:
        task_id = task['id']
        spec_path = _resolve_spec(task['spec'])
        skills = task.get('skills') or batch.get('default_skills')
        update_progress(progress_file, task_id, 'in_progress', None)
        started = time.monotonic()
        receipt = None
        attempts = 0
        passed = False

        code, receipt = worker_fn(spec_path=str(spec_path), repo_path=str(repo), model=model,
                                  max_turns=task.get('max_turns', 40), run_budget=task.get('run_budget', 900),
                                  verify=task['verify'], allow_dirty=False, rollback_on_fail=False, skills=skills)
        attempts += 1
        passed = code == 0

        if not passed and attempts <= max_retries:
            retry_spec = write_retry_spec(spec_path, task['verify'],
                                          receipt.get('verify_tail', '') if receipt else '',
                                          receipt.get('diff_stat', '') if receipt else '',
                                          retries_dir, task_id, attempts)
            code, receipt = worker_fn(spec_path=str(retry_spec), repo_path=str(repo), model=model,
                                      max_turns=task.get('max_turns', 40), run_budget=task.get('run_budget', 900),
                                      verify=task['verify'], allow_dirty=True, rollback_on_fail=False, skills=skills)
            attempts += 1
            passed = code == 0

        duration_sec = round(time.monotonic() - started, 2)
        commit_sha = None
        receipt_path = receipt.get('receipt_path') if receipt else None
        if passed:
            note = 'Batch task done'
            update_progress(progress_file, task_id, 'done', note, receipt_path)
            if auto_commit:
                commit_sha = commit_task(repo, task['commit_message'])
                update_progress(progress_file, task_id, 'done', 'Batch task done (commit ' + commit_sha + ')', receipt_path)
        else:
            note = 'Verification failed after ' + str(attempts) + ' attempt(s)'
            update_progress(progress_file, task_id, 'blocked', note, receipt_path)
            summary['tasks'].append({'id': task_id, 'status': 'blocked', 'attempts': attempts,
                                     'commit': None, 'duration_sec': duration_sec, 'receipt': receipt_path})
            receipts_dir.mkdir(parents=True, exist_ok=True)
            ts = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')
            summary_path = receipts_dir / (ts + '_batch_' + batch['name'] + '.json')
            with open(summary_path, 'w', encoding='utf-8') as stream:
                json.dump(summary, stream, ensure_ascii=False, indent=2)
            print('Batch stopped at task ' + task_id + ' (blocked). Summary: ' + str(summary_path))
            return (1, summary)

        summary['tasks'].append({'id': task_id, 'status': 'done', 'attempts': attempts,
                                 'commit': commit_sha, 'duration_sec': duration_sec, 'receipt': receipt_path})

    receipts_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')
    summary_path = receipts_dir / (ts + '_batch_' + batch['name'] + '.json')
    with open(summary_path, 'w', encoding='utf-8') as stream:
        json.dump(summary, stream, ensure_ascii=False, indent=2)

    print('Batch summary:')
    for entry in summary['tasks']:
        print('  ' + entry['id'] + ' | ' + entry['status'] + ' | attempts=' + str(entry['attempts']) +
              ' | commit=' + str(entry['commit'] or '-') + ' | duration=' + str(entry['duration_sec']) + 's')
    print('Summary JSON: ' + str(summary_path))
    return (0, summary)


def main():
    parser = argparse.ArgumentParser(description='Run a batch of worker tasks sequentially through hermes chat --oneshot.')
    parser.add_argument('--batch', required=True, help='Path to the batch manifest JSON file')
    parser.add_argument('--repo', default=str(Path(__file__).resolve().parents[2]), help='Target git repository')
    parser.add_argument('--progress', default=None, help='Path to PROGRESS.json (default: <repo>/PROGRESS.json)')
    parser.add_argument('--dry-run', action='store_true', help='Validate specs and print the plan without running Hermes or committing')
    args = parser.parse_args()
    code, _ = run_batch(args.batch, args.repo, args.progress, args.dry_run)
    raise SystemExit(code)


if __name__ == '__main__':
    main()