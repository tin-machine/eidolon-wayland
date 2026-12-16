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
            function = {'header_line': line, 'blocks': []}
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
                     'local_def_use': [], 'live_in_candidates': []}
            function['blocks'].append(block)
            definitions = {}
            continue
        if text == '}':
            block = None
        if block is None or not text:
            continue
        assignment = re.fullmatch(r'(_\d+) = (.+);', text)
        if ' -> ' in text:
            block['successors'] = re.findall(r'\bbb\d+\b', text.split(' -> ', 1)[1])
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
    return {'profile': 'rustc-1.95-text-subset-v1', 'candidate_only': True,
            'sha256': hashlib.sha256(data).hexdigest(), 'functions': functions,
            'unclassified_lines': unknown}


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
