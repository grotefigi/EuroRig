"""Local worker runner: delegate a markdown task spec to `hermes chat --oneshot`."""
import argparse
import json
import os
import shutil
import subprocess
import sys as _sys
import time
from datetime import datetime, timezone
from pathlib import Path

_orch_dir = str(Path(__file__).resolve().parent)
if _orch_dir not in _sys.path:
    _sys.path.insert(0, _orch_dir)
import graphify_context as _graphify_mod

_GIT_EXE = None


def parse_review_verdict(output):
    """Parse a local diff review output into (approved: bool, findings: str).

    Returns (False, findings) ONLY when an explicit VERDICT: BLOCK line is present;
    otherwise approves so reviewer hiccups never deadlock a passing build.
    """
    text = output or ''
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    blocked = False
    for ln in lines:
        norm = ln.upper().replace(' ', '')
        if 'VERDICT:BLOCK' in norm or 'VERDICTBLOCK' in norm:
            blocked = True
        elif 'VERDICT:APPROVE' in norm or 'VERDICTAPPROVE' in norm:
            blocked = False
    if not blocked:
        return (True, '')
    findings = [ln for ln in lines if 'verdict' not in ln.lower()]
    return (False, '\n'.join(findings) if findings else 'Reviewer blocked with no details.')


def _git_exe():
    global _GIT_EXE
    if _GIT_EXE is not None:
        return _GIT_EXE
    import shutil
    candidates = []
    which = shutil.which('git')
    if which:
        candidates.append(which)
    for path in (r'C:\Program Files\Git\cmd\git.exe', r'C:\Program Files\Git\bin\git.exe'):
        if Path(path).exists():
            candidates.append(path)
    for candidate in candidates:
        try:
            subprocess.run([candidate, '--version'], capture_output=True, timeout=10)
            _GIT_EXE = candidate
            return candidate
        except (OSError, subprocess.TimeoutExpired):
            continue
    _GIT_EXE = 'git'
    return 'git'


def is_ignored_status_path(path):
    normalized = str(path).replace('\\', '/')
    return normalized == 'PROGRESS.json' or normalized.startswith('tasks/') or normalized.startswith('.orchestrator/')


def get_dirty_paths(repo):
    result = subprocess.run([_git_exe(), 'status', '--porcelain'], cwd=repo, capture_output=True, text=True)
    paths = []
    for line in result.stdout.splitlines():
        if not line.strip():
            continue
        path = line[3:].strip()
        if path and not is_ignored_status_path(path):
            paths.append(path)
    return paths


def get_untracked_paths(repo):
    result = subprocess.run([_git_exe(), 'ls-files', '--others', '--exclude-standard'], cwd=repo, capture_output=True, text=True)
    return {line.strip() for line in result.stdout.splitlines() if line.strip()}


def build_hermes_cmd(spec, repo, model, max_turns, run_budget, skills=None):
    cmd = [
        'hermes', 'chat',
        '--query-file', str(Path(spec).resolve()),
        '--oneshot',
        '-m', model,
        '--in', str(Path(repo).resolve()),
        '--yolo',
        '--max-turns', str(max_turns),
        '--run-budget', str(run_budget),
        '--no-restore-cwd',
    ]
    if skills:
        cmd += ['-s', skills]
    return cmd


def _git(repo, *args):
    result = subprocess.run([_git_exe()] + list(args), cwd=repo, capture_output=True, text=True)
    return result.stdout.strip()


def run_worker(spec_path, repo_path, model='qwen4-creejee', max_turns=40, run_budget=900,
               verify=None, receipt_dir='.orchestrator/receipts', allow_dirty=False,
               rollback_on_fail=False, dry_run=False, skills=None,
               device_verify=None, local_review=False, graphify_context=True):
    spec = Path(spec_path)
    repo = Path(repo_path)
    if not spec.is_file():
        print('ERROR: spec file not found: ' + str(spec))
        return (2, None)
    if not (repo / '.git').exists():
        print('ERROR: not a git repository: ' + str(repo))
        return (2, None)

    if not allow_dirty:
        dirty = get_dirty_paths(repo)
        if dirty:
            print('ERROR: working tree is dirty:')
            for path in dirty:
                print('  ' + path)
            return (2, None)

    if dry_run:
        cmd = build_hermes_cmd(spec, repo, model, max_turns, run_budget, skills)
        print('DRY RUN command:')
        print(' '.join(cmd))
        return (0, None)

    started_at = datetime.now(timezone.utc).isoformat()
    start_time = time.monotonic()
    head_before = _git(repo, 'rev-parse', 'HEAD')
    untracked_before = get_untracked_paths(repo)

    receipt_dir = Path(receipt_dir)
    if not receipt_dir.is_absolute():
        receipt_dir = repo / receipt_dir
    receipt_dir.mkdir(parents=True, exist_ok=True)
    ts = datetime.now(timezone.utc).strftime('%Y%m%d-%H%M%S')
    log_path = receipt_dir / (ts + '_' + spec.stem + '.log')
    receipt_path = receipt_dir / (ts + '_' + spec.stem + '.json')

    query_path = spec
    if graphify_context:
        try:
            spec_text = spec.read_text(encoding='utf-8', errors='replace')
        except OSError:
            spec_text = ''
        ctx = _graphify_mod.build_graphify_context(spec_text, str(repo / 'graphify-out' / 'graph.json'))
        if ctx:
            enriched_path = receipt_dir / (ts + '_' + spec.stem + '_enriched.md')
            enriched_path.write_text(spec_text + '\n\n' + ctx, encoding='utf-8')
            query_path = enriched_path

    cmd = build_hermes_cmd(query_path, repo, model, max_turns, run_budget, skills)
    hermes_result = subprocess.run(cmd, cwd=repo, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                   text=True, encoding='utf-8', errors='replace',
                                   env={**os.environ, 'PYTHONIOENCODING': 'utf-8'})
    log_parts = [hermes_result.stdout or '']

    verify_rc = None
    verify_output = ''
    if verify:
        verify_result = subprocess.run(verify, shell=True, cwd=repo, stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace')
        verify_rc = verify_result.returncode
        verify_output = verify_result.stdout or ''
        log_parts.append('\n=== verify command ===\n' + verify)
        log_parts.append(verify_output)

    passed = hermes_result.returncode == 0 and verify_rc in (None, 0)

    device_verify_exit_code = None
    device_verify_tail = ''
    if device_verify and passed:
        dev_result = subprocess.run(device_verify, shell=True, cwd=repo, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace')
        device_verify_exit_code = dev_result.returncode
        device_verify_tail = dev_result.stdout or ''
        log_parts.append('\n=== device verify command ===\n' + device_verify)
        log_parts.append(device_verify_tail)
        if device_verify_exit_code != 0:
            passed = False
            verify_output = (verify_output + '\n' + device_verify_tail).strip()

    review_verdict = None
    review_notes = ''
    if local_review and passed:
        diff_text = _git(repo, 'diff')
        capped = diff_text.encode('utf-8', errors='replace')[:24576].decode('utf-8', errors='replace')
        review_path = receipt_dir / (ts + '_' + spec.stem + '_review.md')
        try:
            spec_text = spec.read_text(encoding='utf-8', errors='replace')
        except OSError:
            spec_text = ''
        review_path.write_text(spec_text + '\n\n## Git Diff\n```\n' + capped + '\n```', encoding='utf-8')
        review_cmd = ['hermes', 'chat', '--query-file', str(review_path), '--oneshot',
                      '-m', model, '-s', 'senior-self-review,caveman',
                      '--max-turns', '6', '--run-budget', '180', '--no-restore-cwd']
        rev_result = subprocess.run(review_cmd, cwd=repo, stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, encoding='utf-8', errors='replace')
        review_output = rev_result.stdout or ''
        log_parts.append('\n=== local diff review ===\n' + review_output)
        approved, findings = parse_review_verdict(review_output)
        if approved:
            review_verdict = 'APPROVE'
        else:
            review_verdict = 'BLOCK'
            review_notes = findings
            passed = False
            verify_output = (verify_output + '\n=== Review BLOCKED ===\n' + findings).strip()

    with open(log_path, 'w', encoding='utf-8') as stream:
        stream.write('\n'.join(log_parts))

    diff_stat = _git(repo, 'diff', '--stat')
    changed_files = _git(repo, 'status', '--short')

    rolled_back = False
    if not passed and rollback_on_fail:
        subprocess.run([_git_exe(), 'checkout', '--', '.'], cwd=repo, capture_output=True, text=True)
        for path in get_untracked_paths(repo) - untracked_before:
            if is_ignored_status_path(path):
                continue
            target = repo / path
            if target.is_dir():
                shutil.rmtree(target, ignore_errors=True)
            elif target.exists():
                target.unlink()
        rolled_back = True

    duration_sec = round(time.monotonic() - start_time, 2)
    verify_tail = '\n'.join(verify_output.splitlines()[-30:]) if verify_output else ''
    receipt = {
        'spec': str(spec.resolve()),
        'model': model,
        'started_at': started_at,
        'duration_sec': duration_sec,
        'head_before': head_before,
        'hermes_exit_code': hermes_result.returncode,
        'verify_cmd': verify,
        'verify_exit_code': verify_rc,
        'passed': passed,
        'rolled_back': rolled_back,
        'diff_stat': diff_stat,
        'changed_files': changed_files,
        'verify_tail': verify_tail,
        'log_path': str(log_path),
        'receipt_path': str(receipt_path),
        'device_verify_exit_code': device_verify_exit_code,
        'device_verify_tail': device_verify_tail,
        'review_verdict': review_verdict,
        'review_notes': review_notes,
    }
    with open(receipt_path, 'w', encoding='utf-8') as stream:
        json.dump(receipt, stream, ensure_ascii=False, indent=2)

    changed_count = len(changed_files.splitlines()) if changed_files else 0
    print('STATUS: ' + ('PASS' if passed else 'FAIL'))
    print('Duration: ' + str(duration_sec) + 's')
    print('Hermes exit code: ' + str(hermes_result.returncode))
    print('Verify exit code: ' + (str(verify_rc) if verify_rc is not None else 'not run'))
    print('Device verify exit code: ' + (str(device_verify_exit_code) if device_verify_exit_code is not None else 'not run'))
    print('Review verdict: ' + (review_verdict or 'not run'))
    print('Changed files: ' + str(changed_count))
    if diff_stat:
        print('Diff stat:')
        for line in diff_stat.splitlines()[:5]:
            print('  ' + line)
    print('Receipt: ' + str(receipt_path))
    return (0 if passed else 1, receipt)


def main():
    parser = argparse.ArgumentParser(description='Run a markdown task spec through hermes chat --oneshot.')
    parser.add_argument('--spec', required=True, help='Path to the markdown task spec file')
    parser.add_argument('--repo', default=str(Path(__file__).resolve().parents[2]), help='Target git repository')
    parser.add_argument('--model', default='qwen4-creejee', help='Local model name')
    parser.add_argument('--max-turns', type=int, default=40, help='Max agent turns for Hermes')
    parser.add_argument('--run-budget', type=int, default=900, help='Max seconds for Hermes run')
    parser.add_argument('--verify', default=None, help='Optional shell command to run in --repo after Hermes exits')
    parser.add_argument('--receipt-dir', default='.orchestrator/receipts', help='Directory for logs and JSON receipts')
    parser.add_argument('--allow-dirty', action='store_true', help='Allow running even if git working tree is dirty')
    parser.add_argument('--rollback-on-fail', action='store_true', help='Restore repo state on failure')
    parser.add_argument('--dry-run', action='store_true', help='Validate and print the hermes command without running it')
    parser.add_argument('--skills', default=None, help='Optional comma-separated Hermes skills to pass via -s')
    parser.add_argument('--device-verify', default=None, help='Optional secondary verification command (e.g. adb instrument) run only after verify passes')
    parser.add_argument('--local-review', action='store_true', help='Run a clean 0-history local diff review via hermes chat after passing checks')
    parser.add_argument('--no-graphify-context', action='store_true', help='Disable Graphify pre-context injection into the worker query')
    args = parser.parse_args()
    code, _ = run_worker(args.spec, args.repo, args.model, args.max_turns, args.run_budget,
                          args.verify, args.receipt_dir, args.allow_dirty, args.rollback_on_fail, args.dry_run,
                          args.skills, device_verify=args.device_verify, local_review=args.local_review,
                          graphify_context=not args.no_graphify_context)
    raise SystemExit(code)


if __name__ == '__main__':
    main()