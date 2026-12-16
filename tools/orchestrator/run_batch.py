"""Local batch supervisor: run a JSON manifest of worker tasks through hermes chat --oneshot.

Sequential execution is the default. Tasks sharing a non-empty "parallel_group" run
concurrently in isolated git worktrees under <repo>/.orchestrator/worktrees/<task_id>,
then their commits are cherry-picked onto the current branch in manifest order.
"""
import argparse
import json
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path

_orch_dir = str(Path(__file__).resolve().parent)
if _orch_dir not in sys.path:
    sys.path.insert(0, _orch_dir)

import run_worker
import graphify_context as _graphify_mod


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


def ensure_worktree(repo, task_id):
    git = run_worker._git_exe()
    wt = repo / '.orchestrator' / 'worktrees' / task_id
    if wt.exists():
        subprocess.run([git, 'worktree', 'remove', '--force', str(wt)], cwd=repo, capture_output=True, text=True)
    branch = 'orch-' + task_id
    res = subprocess.run([git, 'worktree', 'add', str(wt), '-b', branch], cwd=repo, capture_output=True, text=True)
    if res.returncode != 0:
        res = subprocess.run([git, 'worktree', 'add', str(wt), '--detach'], cwd=repo, capture_output=True, text=True)
    return wt, res.returncode == 0, (res.stderr or res.stdout).strip()[:200]


def remove_worktree(repo, task_id):
    git = run_worker._git_exe()
    wt = repo / '.orchestrator' / 'worktrees' / task_id
    subprocess.run([git, 'worktree', 'remove', '--force', str(wt)], cwd=repo, capture_output=True, text=True)


def cherry_pick_onto_main(repo, sha):
    git = run_worker._git_exe()
    res = subprocess.run([git, '-c', 'user.name=EuroRig Orchestrator',
                          '-c', 'user.email=orchestrator@euro-rig.local',
                          'cherry-pick', sha], cwd=repo, capture_output=True, text=True)
    if res.returncode != 0:
        subprocess.run([git, 'cherry-pick', '--abort'], cwd=repo, capture_output=True, text=True)
        return False, (res.stderr or res.stdout).strip()[:300]
    return True, ''


def _worker_kwargs(task, batch, model, allow_dirty=False):
    skills = task.get('skills') or batch.get('default_skills')
    return dict(
        model=model,
        max_turns=task.get('max_turns', 40),
        run_budget=task.get('run_budget', 900),
        verify=task['verify'],
        allow_dirty=allow_dirty,
        rollback_on_fail=False,
        skills=skills,
        device_verify=task.get('device_verify') or batch.get('device_verify'),
        local_review=bool(task.get('local_review', batch.get('local_review', False))),
        graphify_context=bool(task.get('graphify_context', True)),
    )


def _refresh_graph(repo):
    try:
        ok = _graphify_mod.refresh_graph_ast(str(repo))
        print('Graphify AST refresh after commit: ' + ('OK' if ok else 'skipped/failed (graphify unavailable)'))
    except Exception as exc:
        print('Graphify refresh error: ' + str(exc)[:120])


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
            group = (task.get('parallel_group') or '').strip()
            line = '  ' + task['id'] + ': spec=' + task['spec'] + ', verify=' + task['verify'] + ', skills=' + str(skills)
            if group:
                line += ', parallel_group=' + group
            print(line)
        return (0, {'name': batch['name'], 'dry_run': True, 'tasks': []})

    model = batch.get('model', 'qwen4-creejee')
    max_retries = batch.get('max_retries', 1)
    auto_commit = bool(batch.get('auto_commit', False))
    progress_file = Path(progress_path) if progress_path else repo / 'PROGRESS.json'
    receipts_dir = repo / '.orchestrator' / 'receipts'
    retries_dir = repo / '.orchestrator' / 'retries'

    summary = {'name': batch['name'], 'model': model, 'tasks': [],
               'started_at': datetime.now(timezone.utc).isoformat()}

    def _stop_summary(task_id):
        receipts_dir.mkdir(parents=True, exist_ok=True)
        ts = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')
        summary_path = receipts_dir / (ts + '_batch_' + batch['name'] + '.json')
        with open(summary_path, 'w', encoding='utf-8') as stream:
            json.dump(summary, stream, ensure_ascii=False, indent=2)
        print('Batch stopped at task ' + task_id + ' (blocked). Summary: ' + str(summary_path))

    def _record(task, passed, receipt, attempts, duration_sec, precomputed_sha=None):
        task_id = task['id']
        receipt_path = receipt.get('receipt_path') if receipt else None
        commit_sha = precomputed_sha
        if passed:
            update_progress(progress_file, task_id, 'done', 'Batch task done', receipt_path)
            if auto_commit and commit_sha is None:
                commit_sha = commit_task(repo, task['commit_message'])
                update_progress(progress_file, task_id, 'done', 'Batch task done (commit ' + commit_sha + ')', receipt_path)
            if bool(task.get('refresh_graph', batch.get('refresh_graph', False))):
                _refresh_graph(repo)
        else:
            update_progress(progress_file, task_id, 'blocked',
                             'Verification failed after ' + str(attempts) + ' attempt(s)', receipt_path)
        summary['tasks'].append({'id': task_id, 'status': 'done' if passed else 'blocked',
                                 'attempts': attempts, 'commit': commit_sha,
                                 'duration_sec': duration_sec, 'receipt': receipt_path})

    def _run_single(task):
        spec_path = _resolve_spec(task['spec'])
        update_progress(progress_file, task['id'], 'in_progress', None)
        started = time.monotonic()
        receipt = None
        code, receipt = worker_fn(spec_path=str(spec_path), repo_path=str(repo), **_worker_kwargs(task, batch, model))
        attempts = 1
        passed = code == 0
        if not passed and attempts <= max_retries:
            retry_spec = write_retry_spec(spec_path, task['verify'],
                                          receipt.get('verify_tail', '') if receipt else '',
                                          receipt.get('diff_stat', '') if receipt else '',
                                          retries_dir, task['id'], attempts)
            code, receipt = worker_fn(spec_path=str(retry_spec), repo_path=str(repo),
                                      **_worker_kwargs(task, batch, model, allow_dirty=True))
            attempts += 1
            passed = code == 0
        duration_sec = round(time.monotonic() - started, 2)
        return task, passed, receipt, attempts, duration_sec

    def _run_parallel_group(group_tasks):
        worktrees = {}
        results = {}
        try:
            for task in group_tasks:
                wt, ok, err = ensure_worktree(repo, task['id'])
                if not ok:
                    raise RuntimeError('worktree add failed for ' + task['id'] + ': ' + err)
                worktrees[task['id']] = wt

            def _worker(task):
                wt = worktrees[task['id']]
                update_progress(progress_file, task['id'], 'in_progress', None)
                started = time.monotonic()
                code, receipt = worker_fn(spec_path=str(_resolve_spec(task['spec'])), repo_path=str(wt),
                                          **_worker_kwargs(task, batch, model))
                attempts = 1
                passed = code == 0
                if not passed and attempts <= max_retries:
                    retry_spec = write_retry_spec(_resolve_spec(task['spec']), task['verify'],
                                                  receipt.get('verify_tail', '') if receipt else '',
                                                  receipt.get('diff_stat', '') if receipt else '',
                                                  retries_dir, task['id'], attempts)
                    code, receipt = worker_fn(spec_path=str(retry_spec), repo_path=str(wt),
                                              **_worker_kwargs(task, batch, model, allow_dirty=True))
                    attempts += 1
                    passed = code == 0
                duration_sec = round(time.monotonic() - started, 2)
                return task['id'], passed, receipt, attempts, duration_sec

            with ThreadPoolExecutor(max_workers=max(1, len(group_tasks))) as ex:
                for tid, passed, receipt, attempts, duration_sec in ex.map(_worker, group_tasks):
                    results[tid] = (passed, receipt, attempts, duration_sec)

            for task in group_tasks:
                tid = task['id']
                passed, receipt, attempts, duration_sec = results[tid]
                wt = worktrees[tid]
                main_sha = None
                if passed:
                    commit_task(wt, task['commit_message'])
                    sha = subprocess.run([run_worker._git_exe(), 'rev-parse', 'HEAD'], cwd=wt,
                                         capture_output=True, text=True).stdout.strip()
                    ok, err = cherry_pick_onto_main(repo, sha)
                    if not ok:
                        passed = False
                        receipt = dict(receipt or {})
                        receipt['verify_tail'] = (receipt.get('verify_tail', '') + '\ncherry-pick conflict: ' + err).strip()
                    else:
                        main_sha = subprocess.run([run_worker._git_exe(), 'rev-parse', '--short', 'HEAD'], cwd=repo,
                                                  capture_output=True, text=True).stdout.strip()
                results[tid] = (passed, receipt, attempts, duration_sec, main_sha)
        finally:
            for tid in worktrees:
                remove_worktree(repo, tid)

        return [(task, results[task['id']][0], results[task['id']][1],
                 results[task['id']][2], results[task['id']][3], results[task['id']][4]) for task in group_tasks]

    i = 0
    while i < len(tasks):
        task = tasks[i]
        group = (task.get('parallel_group') or '').strip()
        if not group:
            t, passed, receipt, attempts, duration_sec = _run_single(task)
            _record(t, passed, receipt, attempts, duration_sec)
            if not passed:
                _stop_summary(task['id'])
                return (1, summary)
            i += 1
        else:
            group_tasks = [task]
            j = i + 1
            while j < len(tasks) and (tasks[j].get('parallel_group') or '').strip() == group:
                group_tasks.append(tasks[j])
                j += 1
            try:
                results = _run_parallel_group(group_tasks)
            except RuntimeError as exc:
                print('ERROR: parallel group failed: ' + str(exc))
                return (2, summary)
            for t, passed, receipt, attempts, duration_sec, main_sha in results:
                _record(t, passed, receipt, attempts, duration_sec, precomputed_sha=main_sha)
                if not passed:
                    _stop_summary(t['id'])
                    return (1, summary)
            i = j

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