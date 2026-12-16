"""Measure parser coverage on committed Rust/Kotlin blobs without running builds."""
import hashlib
import json
import os
from pathlib import Path
import tempfile
import re
import subprocess
from importlib.metadata import version

from tree_sitter import Language, Parser
import tree_sitter_kotlin
import tree_sitter_rust


def git(*args):
    return subprocess.check_output(['git', *args])


def cache_key(extension, path, oid):
    packages = ('tree-sitter', 'tree-sitter-rust', 'tree-sitter-kotlin')
    profile = [version(name).encode() for name in packages]
    return hashlib.sha256(b'\0'.join([Path(__file__).read_bytes(), *profile,
                                       extension, path, oid])).hexdigest()


def save_row(dest, row):
    with tempfile.NamedTemporaryFile(dir=dest.parent, mode='w', delete=False) as stream:
        json.dump(row, stream)
    os.replace(stream.name, dest)


def measure(commit, extension, grammar, cache=None):
    parser = Parser(Language(grammar.language()))
    failures = []
    functions = []
    calls = []
    count = 0
    for entry in git('ls-tree', '-rz', commit).split(b'\0'):
        if not entry or not entry.endswith(extension):
            continue
        meta, path = entry.split(b'\t', 1)
        mode, kind, oid = meta.split()
        if kind != b'blob' or not mode.startswith(b'100'):
            continue
        count += 1
        base = len(functions)
        start = len(calls)
        if cache is not None:
            dest = cache / cache_key(extension, path, oid)
            if dest.is_file():
                row = json.loads(dest.read_bytes())
                functions.extend(row['functions'])
                calls.extend(dict(c, caller=c['caller'] + base) for c in row['calls'])
                failures.extend(row['failures'])
                continue
        root = parser.parse(git('cat-file', 'blob', oid)).root_node
        package = re.search(rb'(?m)^package ([a-zA-Z0-9.]+)$', root.text)
        stack = [(root, None)]
        while stack:
            node, owner = stack.pop()
            if node.type == 'call_expression' and owner is not None and not node.has_error:
                target = node.named_children[0] if node.named_children else None
                if target and target.type == 'identifier':
                    calls.append({'caller': owner, 'spelling': target.text.decode(),
                                  'line': node.start_point.row + 1})
            if node.type in ('function_item', 'function_declaration'):
                owner = None
                name = node.child_by_field_name('name')
                if name and not node.has_error:
                    owner = len(functions)
                    functions.append({'name': name.text.decode(),
                                      'partial_file': root.has_error,
                                      'byte': node.start_byte, 'path': path.decode(errors='surrogateescape'),
                                      'line': node.start_point.row + 1})
                    if (package and node.type == 'function_declaration'
                            and node.parent.parent and node.parent.parent.type == 'object_declaration'
                            and re.search(rb'\bexternal\s+fun\b', node.text)):
                        cls = node.parent.parent.child_by_field_name('name')
                        if (cls and re.fullmatch(rb'[A-Za-z][A-Za-z0-9]*', cls.text)
                                and re.fullmatch(rb'[A-Za-z][A-Za-z0-9]*', name.text)):
                            functions[-1]['jni_name'] = 'Java_' + '_'.join((
                                package[1].decode().replace('.', '_'), cls.text.decode(),
                                name.text.decode()))
            stack.extend((c, owner) for c in reversed(node.named_children))
        if root.has_error:
            node = root
            while not (node.is_error or node.is_missing):
                child = next((c for c in node.children if c.has_error or c.is_missing), None)
                if child is None:
                    break  # Smallest enclosing node with an error flag.
                node = child
            failures.append({'path': path.decode(errors='surrogateescape'),
                             'line': node.start_point.row + 1, 'type': node.type})
        if cache is not None:
            save_row(dest, dict(functions=functions[base:],
                                calls=[dict(c, caller=c['caller'] - base) for c in calls[start:]],
                                failures=failures[-1:] if root.has_error else []))
    by_name = {}
    for index, function in enumerate(functions):
        by_name.setdefault(function['name'], []).append(index)
    for call in calls:
        matches = by_name.get(call['spelling'], [])
        call['resolution'] = ('ambiguous' if len(matches) > 1 else
                              'lexical_candidate' if matches else 'unresolved')
        call['candidate_count'] = len(matches)
        call['candidates'] = matches[:16]
    return {'calls': calls, 'functions': functions, 'files': count, 'parsed_without_errors': count - len(failures),
            'first_error_per_file': failures}


def main(argv=None):
    import argparse
    from deep_native_slice import neighborhood

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--symbol', help='revision-local ID, e.g. kotlin:10')
    parser.add_argument('--revision', help='required full HEAD SHA for --symbol')
    parser.add_argument('--hops', type=int, choices=range(4), default=1)
    parser.add_argument('--javap', action='append', type=argparse.FileType('rb'),
                        help='one external javap -p -s -c listing; provenance not verified')
    parser.add_argument('--incremental', action='store_true',
                        help='reuse trusted per-blob syntax rows in the local Git directory')
    parser.add_argument('--verify', type=Path, help='compare full JSON with a fresh rebuild')
    args = parser.parse_args(argv)
    if args.verify and (args.incremental or args.symbol is not None):
        parser.error('--verify requires a full uncached graph')
    sha = git('rev-parse', 'HEAD').decode().strip()
    if args.symbol is not None and args.revision != sha:
        parser.error('missing or stale revision')
    cache = None
    if args.incremental:
        cache = Path(os.fsdecode(git('rev-parse', '--absolute-git-dir').rstrip(b'\n'))) / 'deep-native-cache'
        cache.mkdir(mode=0o700, exist_ok=True)
    rust = measure(sha, b'.rs', tree_sitter_rust, cache)
    kotlin = measure(sha, b'.kt', tree_sitter_kotlin, cache)
    exports = {}
    for index, f in enumerate(rust['functions']):
        exports.setdefault(f['name'], []).append(index)
    links = [{'kotlin': i, 'rust': target, 'resolution': 'short_name_candidate'}
             for i, f in enumerate(kotlin['functions'])
             for target in exports.get(f.get('jni_name'), [])]
    graph = {'schema': 1, 'revision': sha, 'versions': {name: version(name) for name in
                     ('tree-sitter', 'tree-sitter-kotlin', 'tree-sitter-rust')},
                      'rust': rust, 'kotlin': kotlin, 'jni_candidates': links}
    if args.javap:
        from deep_jni import refine
        try:
            refine(graph, (stream.read() for stream in args.javap))
        except ValueError as error:
            parser.error(str(error))
    if args.symbol is not None:
        try:
            graph = neighborhood(graph, args.symbol, args.hops)
            if args.javap:
                graph['external_revision_verified'] = False
        except ValueError as error:
            parser.error(str(error))
    graph['generator'] = {
        name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
        for name in ('deep_native_baseline.py', 'deep_native_slice.py', 'deep_jni.py',
                     'deep_jvm.py', 'deep_structure.py')}
    if git('rev-parse', 'HEAD').decode().strip() != sha:
        parser.error('HEAD changed during analysis')
    encoded = json.dumps(graph, indent=2)
    if args.verify:
        if args.verify.read_bytes() != (encoded + '\n').encode():
            parser.error('native graph differs from fresh rebuild')
        print(json.dumps({'status': 'matches_rebuild', 'revision': sha}))
    else:
        print(encoded)


if __name__ == '__main__':
    main()
