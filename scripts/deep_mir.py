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


def _jni_value_type(text):
    """Strip qualification only after matching a supported by-value type."""
    primitive = re.fullmatch(r'(?:(?:::)?(?:std|core)::primitive::)?(i32|i64)', text)
    if primitive:
        return primitive[1]
    wrapper = re.fullmatch(r"([\w:]+)(?:<'[A-Za-z_]\w*>)?", text)
    if not wrapper:
        return None
    name = wrapper[1]
    # Bare fixture names and the supported JNI paths only, not arbitrary suffixes.
    if name in ('EnvUnowned', 'JClass', 'JString'):
        return name
    if name.removeprefix('::') in ('jni::EnvUnowned', 'jni::objects::JClass',
                                    'jni::objects::JString'):
        return name.rsplit('::', 1)[-1]
    return None


def _jni_step(text, line):
    """Strict value-preserving subset for JNI handle summaries, not a general MIR parser."""
    field = re.fullmatch(r'(_\d+) = ([\w:]+) \{ (\w+): (?:copy|move) (_\d+) \};', text)
    if field:
        return ['pack', line, *field.groups()]
    # This two-instruction creation profile has no local definition to follow.
    value = re.fullmatch(r'_0 = const ([1-9][0-9]{0,18})_i64;', text)
    if value and int(value[1]) < 2**63:
        return ['result', line]
    if re.fullmatch(r'_0 = const -?\d+_i32;', text):
        return ['status', line]
    drop = re.fullmatch(
        r'drop\((_\d+)\) -> \[return: bb\d+, '
        r'unwind(?:: bb\d+| continue| unreachable| terminate\((?:abi|cleanup)\))\];', text)
    if drop:
        return ['drop', line, drop[1]]
    if re.fullmatch(r'goto -> bb\d+;', text):
        return ['goto', line]
    if text in EXITS:
        return [text[:-1], line]
    return ['unsupported', line]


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
            if function['name'].split('::')[-1].startswith('Java_'):
                header = re.fullmatch(r'fn [^(]+\(_1: ([^,]+), _2: ([^,]+), _3: ([^,)]+)\) -> (\w+) \{', raw)
                if header:
                    types = [_jni_value_type(t) for t in header.groups()]
                    if None not in types:
                        function['jni_types'] = types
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
        if block is None and 'jni_types' in function and not function['blocks']:
            local = re.fullmatch(r'let (?:mut )?(_\d+): (.+);', text)
            if local:
                # Retain duplicates: a carrier needs exactly one matching declaration.
                declared = function.setdefault('jni_locals', {})
                declared.setdefault(local[1], []).append(local[2])
        if block is None:
            if not text.startswith(('let ', 'debug ', 'scope ')):
                unknown.append(line)
            continue
        # Quoted constants are not places, calls or branch labels.
        text = re.sub(r'"(?:\\.|[^"\\])*"', '""', text)
        pack = False
        if 'jni_types' in function:
            step = _jni_step(text, line)
            block.setdefault('jni_steps', []).append(step)
            pack = step[0] == 'pack'
        assignment = re.fullmatch(r'(_\d+) = (.+);', text)
        if assignment and not (pack or assignment[2].startswith(('copy ', 'move ', 'const ', '&'))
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


def attach(graph, data, root):
    """Unique file/name joins only. rustc's plain MIR has no reliable source spans."""
    from collections import Counter, defaultdict
    from pathlib import PurePosixPath

    parsed = extract(data)
    by_name = defaultdict(list)
    declarations = Counter()
    for i, item in enumerate(graph['rust']['functions']):
        if item.get('trait_member', {}).get('role') == 'required':
            # A required trait signature has no body to match against MIR.
            continue
        by_name[item['path'], item['name']].append(i)
        if item['name'].startswith('Java_'):
            # Non-exported declarations can still supply a same-named MIR body.
            declarations[item['name']] += 1
    # Count before guessing source paths: inline modules and #[path] can make
    # the apparent file match the wrong implementation.
    bodies = Counter(f['name'].rsplit('::', 1)[-1] for f in parsed['functions'])
    ambiguous = {name for name, count in declarations.items()
                 if count > 1 or bodies[name] > 1}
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
        if method in ambiguous:
            continue
        matches = by_name.get((path, method), [])
        if len(matches) == 1:
            candidates[matches[0]].append(function)
    rows = {str(i): fs[0] for i, fs in candidates.items() if len(fs) == 1}
    graph['mir'] = dict(profile=parsed['profile'], sha256=parsed['sha256'],
                        total=len(parsed['functions']), matched=len(rows),
                        unclassified_lines=len(parsed['unclassified_lines']),
                        join='unique_path_name_candidate', by_rust_index=rows)
    if ambiguous:
        graph['mir']['ambiguous_jni_names'] = sorted(ambiguous)


if __name__ == '__main__':
    print(json.dumps(extract(sys.stdin.buffer.read())))
