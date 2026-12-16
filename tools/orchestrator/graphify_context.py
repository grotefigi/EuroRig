"""Graphify pre-context: inject a compact code map into worker queries, zero LLM calls.

Pure stdlib Python. Reads graphify-out/graph.json (networkx-style nodes/links),
matches symbols referenced in a task spec, and returns a tight Markdown section
that run_worker passes to hermes chat via --query-file.
"""
import argparse
import json
import re
import subprocess
from pathlib import Path


def _extract_symbols(spec_text):
    """Extract backticked tokens, CamelCase identifiers and snake_case filenames."""
    symbols = set()
    for m in re.finditer(r'`([^`\n]{1,120})`', spec_text):
        tok = m.group(1).strip()
        if tok:
            symbols.add(tok)
    for m in re.finditer(r'\b[A-Z][a-zA-Z0-9]{3,40}\b', spec_text):
        symbols.add(m.group(0))
    for m in re.finditer(r'\b[a-z][a-z0-9_]{2,60}\.(py|rs|java|kt|json|md)\b', spec_text):
        symbols.add(m.group(0))
    return symbols


def build_graphify_context(spec_text, graph_json_path, max_entries=24):
    """Return a compact '## Graphify Pre-Loaded Map' Markdown section.

    Returns '' safely when the graph file is missing/unparseable or nothing matches.
    """
    path = Path(graph_json_path)
    if not path.is_file():
        return ''
    try:
        data = json.loads(path.read_text(encoding='utf-8'))
    except (OSError, ValueError):
        return ''
    nodes = data.get('nodes') or []
    links = data.get('links') or data.get('edges') or []
    if not nodes:
        return ''

    symbols = _extract_symbols(spec_text)
    if not symbols:
        return ''

    by_label = {}
    for n in nodes:
        label = str(n.get('label') or '').strip()
        if label:
            by_label.setdefault(label.lower(), []).append(n)
    by_file = {}
    for n in nodes:
        sf = str(n.get('source_file') or '')
        if sf:
            by_file.setdefault(Path(sf).name.lower(), []).append(n)

    matched = []
    seen_ids = set()
    for sym in sorted(symbols, key=lambda s: (-len(s), s)):
        hits = list(by_label.get(sym.lower(), []))
        if not hits and '.' in sym:
            hits.extend(by_file.get(Path(sym).name.lower(), [])[:3])
        for n in hits:
            nid = n.get('id')
            if nid in seen_ids:
                continue
            seen_ids.add(nid)
            matched.append(n)
            if len(matched) >= max_entries:
                break
        if len(matched) >= max_entries:
            break

    if not matched:
        return ''

    adj = {}
    for l in links:
        src, tgt = l.get('source'), l.get('target')
        rel = l.get('relation', '')
        if not src or not tgt:
            continue
        adj.setdefault(src, []).append((tgt, rel))
        adj.setdefault(tgt, []).append((src, rel))
    id_to_node = {n.get('id'): n for n in nodes}

    lines = ['## Graphify Pre-Loaded Map', '']
    for n in matched:
        label = str(n.get('label') or '(unknown)')
        sf = str(n.get('source_file') or '')
        loc = str(n.get('source_location') or '')
        loc_str = (sf + ':' + loc) if sf else ''
        lines.append('- ' + label + (' [' + loc_str + ']' if loc_str else ''))
        for tgt_id, rel in adj.get(n.get('id'), [])[:3]:
            tn = id_to_node.get(tgt_id)
            tlabel = str(tn.get('label')) if tn and tn.get('label') else str(tgt_id)
            lines.append('  - ' + rel + ' -> ' + tlabel)
    return '\n'.join(lines)


def refresh_graph_ast(repo_path):
    """Fast AST-only rebuild of graphify-out/graph.json. True on success, False otherwise."""
    repo = str(Path(repo_path))
    attempts = [
        ['graphify', 'update'],
        ['python', '-m', 'graphify', 'update'],
    ]
    for cmd in attempts:
        try:
            result = subprocess.run(cmd, cwd=repo, capture_output=True, text=True, timeout=600)
            if result.returncode == 0:
                return True
        except (OSError, subprocess.TimeoutExpired):
            continue
    return False


def main():
    parser = argparse.ArgumentParser(description='Build Graphify pre-context for a task spec, or refresh the AST graph.')
    parser.add_argument('--spec', default=None, help='Markdown task spec file to enrich')
    parser.add_argument('--repo', default=str(Path(__file__).resolve().parents[2]), help='Target git repository')
    parser.add_argument('--refresh', action='store_true', help='Run a fast AST-only graphify rebuild instead of building context')
    args = parser.parse_args()

    if args.refresh:
        ok = refresh_graph_ast(args.repo)
        print('Graphify AST refresh: ' + ('OK' if ok else 'FAILED (graphify unavailable or errored)'))
        raise SystemExit(0 if ok else 1)

    if not args.spec:
        parser.error('--spec is required unless --refresh is used')
    spec_path = Path(args.spec)
    if not spec_path.is_file():
        print('ERROR: spec file not found: ' + str(spec_path))
        raise SystemExit(2)
    spec_text = spec_path.read_text(encoding='utf-8', errors='replace')
    ctx = build_graphify_context(spec_text, str(Path(args.repo) / 'graphify-out' / 'graph.json'))
    if ctx:
        print(ctx)
    else:
        print('No Graphify matches for this spec.')
    raise SystemExit(0)


if __name__ == '__main__':
    main()