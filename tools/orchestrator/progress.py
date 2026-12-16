"""v2 All-Europe progress tracker CLI: read and update PROGRESS.json."""
import argparse
import json
import os
import tempfile
from pathlib import Path

VALID_STATUSES = {'pending', 'in_progress', 'done', 'blocked'}
DEFAULT_FILE = Path(__file__).resolve().parents[2] / 'PROGRESS.json'


def load(path):
    with open(path, encoding='utf-8') as stream:
        return json.load(stream)


def save(path, data):
    path = Path(path)
    descriptor, temporary = tempfile.mkstemp(prefix=path.name + '.', suffix='.tmp', dir=str(path.parent))
    try:
        with os.fdopen(descriptor, 'w', encoding='utf-8') as stream:
            json.dump(data, stream, ensure_ascii=True, indent=2)
            stream.write('\n')
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def task_by_id(data, task_id):
    for task in data['tasks']:
        if task['id'] == task_id:
            return task
    raise ValueError('Unknown task id: ' + task_id)


def ready_tasks(data):
    done_ids = {task['id'] for task in data['tasks'] if task['status'] == 'done'}
    return [task for task in data['tasks']
            if task['status'] == 'pending' and all(dep in done_ids for dep in task['deps'])]


def cmd_status(args):
    data = load(args.file)
    tasks = data['tasks']
    phases = {}
    for task in tasks:
        phases.setdefault(task['phase'], []).append(task)
    print('EuroRig v2 progress (scope: ' + str(data.get('scope', '?')) + ')')
    for phase in sorted(phases):
        group = phases[phase]
        done = sum(1 for task in group if task['status'] == 'done')
        percent = round(100.0 * done / len(group), 1) if group else 0.0
        print('Phase ' + str(phase) + ': ' + str(done) + '/' + str(len(group)) + ' done (' + str(percent) + '%)')
    active = [task for task in tasks if task['status'] in ('in_progress', 'blocked')]
    if active:
        print('Active tasks:')
        for task in active:
            print('  ' + task['id'] + ' [' + task['status'] + '] ' + task['title'])
    ready = ready_tasks(data)
    if ready:
        print('Next ready tasks (all deps done):')
        for task in ready:
            print('  ' + task['id'] + ' ' + task['title'])
    else:
        print('No pending tasks are currently unblocked.')


def cmd_next(args):
    data = load(args.file)
    ready = ready_tasks(data)
    if not ready:
        print('No unblocked pending tasks.')
        return
    for task in ready:
        print(task['id'] + ' - ' + task['title'])


def cmd_set(args):
    data = load(args.file)
    task = task_by_id(data, args.task_id)
    if args.status not in VALID_STATUSES:
        raise ValueError('Invalid status: ' + args.status)
    task['status'] = args.status
    if args.note is not None:
        task['note'] = args.note
    if args.receipt is not None:
        task['receipt'] = args.receipt
    save(args.file, data)
    print('Updated ' + task['id'] + ': status=' + task['status'])
    print('  title: ' + task['title'])
    if task.get('note'):
        print('  note: ' + task['note'])
    if task.get('receipt'):
        print('  receipt: ' + task['receipt'])


def main():
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument('--file', default=str(DEFAULT_FILE), help='Path to PROGRESS.json')

    parser = argparse.ArgumentParser(description=__doc__, parents=[common])
    commands = parser.add_subparsers(dest='command', required=True)

    status_parser = commands.add_parser('status', parents=[common], help='Phase-by-phase counts and next ready tasks')
    status_parser.set_defaults(func=cmd_status)

    next_parser = commands.add_parser('next', parents=[common], help='List unblocked pending tasks')
    next_parser.set_defaults(func=cmd_next)

    set_parser = commands.add_parser('set', parents=[common], help='Update a task status/note/receipt')
    set_parser.add_argument('task_id')
    set_parser.add_argument('status', choices=sorted(VALID_STATUSES))
    set_parser.add_argument('--note', default=None)
    set_parser.add_argument('--receipt', default=None)
    set_parser.set_defaults(func=cmd_set)

    args = parser.parse_args()
    try:
        args.func(args)
    except (ValueError, KeyError, OSError) as error:
        print('ERROR: ' + str(error))
        raise SystemExit(2)


if __name__ == '__main__':
    main()