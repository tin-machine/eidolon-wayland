"""Read rustc 1.95 --emit mir text without executing a compiler or build script.

Only simple assignments and branches are supported. Never infer ownership or
source locations from temporary names. Line numbers refer to input MIR.
"""
import hashlib
import json
import re
import sys


EXITS = ('return;', 'resume;', 'unreachable;', 'terminate(abi);')


def _without_type_args(text):
    """Skip the balanced type arguments in a generic call, retaining operands."""
    start = text.find('::<')
    if start < 0:
        return text
    depth = 0
    result = list(text[:start])
    for i in range(start, len(text)):
        char = text[i]
        if char == '<' and (depth or text[i-2:i] == '::'):
            depth += 1
        elif depth and char == '>' and text[i-1] != '-':
            depth -= 1
        elif not depth:
            result.append(char)
    return ''.join(result)


def extract(data):
    functions = []
    unknown = []
    function = block = None
    for line, raw in enumerate(data.decode().splitlines(), 1):
        text = raw.strip()
        if raw.startswith('fn ') and raw.endswith('{'):
            if function is not None:
                raise ValueError('unterminated MIR function')
            function = {'header_line': line, 'name': raw[3:].split('(', 1)[0], 'blocks': []}
            functions.append(function)
            continue
        if raw == '}':
            if block is not None:
                raise ValueError('unterminated MIR block')
            function = None
            continue
        if function is None:
            if text and not text.startswith('//'):
                unknown.append(line)
            continue
        label = re.fullmatch(r'(bb\d+)(?: \(cleanup\))?: \{', text)
        if label:
            if block is not None:
                raise ValueError('unterminated MIR block')
            block = {'id': label[1], 'line': line, 'successors': [],
                     'cleanup': '(cleanup)' in text, 'events': [],
                     'local_def_use': [], 'live_in_candidates': []}
            function['blocks'].append(block)
            definitions = {}
            continue
        if text == '}':
            block = None
            continue
        if not text or text.startswith('//'):
            continue
        if block is None:
            if not text.startswith(('let ', 'debug ', 'scope ')):
                unknown.append(line)
            continue
        # Quoted constants are not places, calls or branch labels.
        text = re.sub(r'"(?:\\.|[^"\\])*"', '""', text)
        assignment = re.fullmatch(r'(_\d+) = (.+);', text)
        if assignment and not (assignment[2].startswith(('copy ', 'move ', 'const ', '&'))
                               or '(' in assignment[2]):
            unknown.append(line)
            definitions.clear()
            continue
        if not (assignment or text.startswith(('switchInt(', 'goto -> ', 'drop('))
                or text in EXITS):
            unknown.append(line)
            definitions.clear()
            continue
        if text.startswith('switchInt(') and not re.fullmatch(
                r'switchInt\(.+\) -> \[(?:-?\d+: bb\d+, )+otherwise: bb\d+\];', text):
            raise ValueError('invalid MIR switch successors')
        if text.startswith('drop(') and text.count(' -> ') != 1:
            unknown.append(line)
            definitions.clear()
            continue
        if ' -> ' in text:
            if block['successors'] or 'exit' in block:
                raise ValueError('multiple MIR terminators')
            tail = text.rsplit(' -> ', 1)[1]
            if text.startswith('goto -> ') and not re.fullmatch(r'goto -> bb\d+;', text):
                raise ValueError('invalid MIR goto successor')
            if text.startswith('drop(') or assignment:
                if not re.fullmatch(
                        r'(?:bb\d+|\[(?:return: bb\d+, )?unwind(?:: bb\d+| continue| unreachable| terminate(?:\((?:abi|cleanup)\))?)\]);', tail):
                    unknown.append(line)
                    definitions.clear()
                    continue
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
        if text in EXITS:
            if block['successors'] or 'exit' in block:
                raise ValueError('multiple MIR terminators')
            block['exit'] = text[:-1]
        operands = assignment[2] if assignment else text
        operands = _without_type_args(operands)
        if assignment:
            # A named function may have the same spelling as a temporary.
            operands = re.sub(r'^_\d+\(', '(', operands)
        operands = re.sub(r': [^()]+(?=\))', '', operands)
        for local in re.findall(r'\b_\d+\b', operands):
            if local in definitions:
                block['local_def_use'].append([local, definitions[local], line])
            else:
                block['live_in_candidates'].append([local, line])
        if assignment:
            definitions[assignment[1]] = line
        if text.startswith('drop('):
            block['drop_candidate_line'] = line
    if function is not None or block is not None:
        raise ValueError('unterminated MIR function or block')
    if not functions or not any(f['blocks'] for f in functions):
        raise ValueError('no supported MIR function bodies')
    if not any(b.get('exit') or b['successors'] for f in functions for b in f['blocks']):
        raise ValueError('no supported MIR function bodies')
    for f in functions:
        ids = {b['id'] for b in f['blocks']}
        if len(ids) != len(f['blocks']) or any(
                not set(b['successors']) <= ids for b in f['blocks']):
            raise ValueError('duplicate or dangling MIR block')
    return {'profile': 'rustc-1.95-text-subset-v2', 'candidate_only': True,
            'sha256': hashlib.sha256(data).hexdigest(), 'functions': functions,
            'unclassified_lines': unknown}


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
