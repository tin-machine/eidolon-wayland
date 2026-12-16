"""Read rustc 1.95 --emit mir text without executing a compiler or build script.

Only simple assignments and branches are supported. Never infer ownership or
source locations from temporary names. Line numbers refer to input MIR.
"""
import hashlib
import json
import re
import sys


def extract(data):
    functions = []
    unknown = []
    function = block = None
    for line, raw in enumerate(data.decode().splitlines(), 1):
        text = raw.strip()
        if raw.startswith('fn ') and raw.endswith('{'):
            function = {'header_line': line, 'name': raw[3:].split('(', 1)[0], 'blocks': []}
            functions.append(function)
            continue
        if raw == '}':
            function = None
            block = None
            continue
        if function is None:
            if text and not text.startswith('//'):
                unknown.append(line)
            continue
        label = re.fullmatch(r'(bb\d+)(?: \(cleanup\))?: \{', text)
        if label:
            block = {'id': label[1], 'line': line, 'successors': [],
                     'cleanup': '(cleanup)' in text, 'events': [],
                     'local_def_use': [], 'live_in_candidates': []}
            function['blocks'].append(block)
            definitions = {}
            continue
        if text == '}':
            block = None
        if block is None or not text:
            continue
        # Quoted constants are not places, calls or branch labels.
        text = re.sub(r'"(?:\\.|[^"\\])*"', '""', text)
        assignment = re.fullmatch(r'(_\d+) = (.+);', text)
        if ' -> ' in text:
            tail = text.rsplit(' -> ', 1)[1]
            block['successors'] = re.findall(r'\bbb\d+\b', tail)
            if unwind := re.search(r'unwind(?::)? (bb\d+|continue|terminate|unreachable)', tail):
                block['unwind'] = unwind[1]
            if assignment:
                block['events'].append(['call', line, assignment[1]])
        for operation, place in re.findall(r'(move |&mut |&|drop\()(_\d+)\b', text):
            kind = {'move ': 'move', '&': 'borrow', '&mut ': 'borrow_mut', 'drop(': 'drop'}[operation]
            block['events'].append([kind, line, place])
        if re.search(r'(?:std|core)::mem::drop(?:::<.*>)?\(', text):
            block['events'].append(['explicit_drop', line, None])
        if text in ('return;', 'resume;', 'unreachable;'):
            block['exit'] = text[:-1]
        if not (assignment or text.startswith(('switchInt(', 'goto -> ', 'drop('))
                or text in ('return;', 'resume;', 'unreachable;')):
            unknown.append(line)
            definitions.clear()
            continue
        for local in re.findall(r'\b_\d+\b', assignment[2] if assignment else text):
            if local in definitions:
                block['local_def_use'].append([local, definitions[local], line])
            else:
                block['live_in_candidates'].append([local, line])
        if assignment:
            definitions[assignment[1]] = line
        if text.startswith('drop('):
            block['drop_candidate_line'] = line
    if not functions or not any(f['blocks'] for f in functions):
        raise ValueError('no supported MIR function bodies')
    for f in functions:
        ids = {b['id'] for b in f['blocks']}
        if len(ids) != len(f['blocks']) or any(
                not set(b['successors']) <= ids for b in f['blocks']):
            raise ValueError('duplicate or dangling MIR block')
    return {'profile': 'rustc-1.95-text-subset-v2', 'candidate_only': True,
            'sha256': hashlib.sha256(data).hexdigest(), 'functions': functions,
            'unclassified_lines': unknown}


def attach(graph, data, root):
    """Unique file/name joins only. rustc's plain MIR has no reliable source spans."""
    from collections import defaultdict
    from pathlib import PurePosixPath

    parsed = extract(data)
    by_name = defaultdict(list)
    for i, item in enumerate(graph['rust']['functions']):
        by_name[item['path'], item['name']].append(i)
    candidates = defaultdict(list)
    for function in parsed['functions']:
        name = function['name']
        impl = re.fullmatch(r'.*<impl at ([^:]+):\d+:\d+: \d+:\d+>::(\w+)', name)
        if impl:
            path, method = impl.groups()
            if not PurePosixPath(path).is_relative_to(root):
                continue
        elif re.fullmatch(r'\w+(?:::\w+)*', name):
            *modules, method = name.split('::')
            path = str(PurePosixPath(root, *modules).with_suffix('.rs') if modules
                       else PurePosixPath(root, 'lib.rs'))
        else:
            continue
        matches = by_name.get((path, method), [])
        if len(matches) == 1:
            candidates[matches[0]].append(function)
    rows = {str(i): fs[0] for i, fs in candidates.items() if len(fs) == 1}
    graph['mir'] = dict(profile=parsed['profile'], sha256=parsed['sha256'],
                        total=len(parsed['functions']), matched=len(rows),
                        unclassified_lines=len(parsed['unclassified_lines']),
                        join='unique_path_name_candidate', by_rust_index=rows)


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
