"""Native Deep uses committed blobs only. Never invokes Cargo, Gradle or a compiler."""
import argparse
import contextlib
from collections import Counter, defaultdict
import hashlib
from importlib import import_module
from importlib.metadata import version
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from deep_evidence import apply, digest, semantic_scope
from deep_flow import summarize
from deep_jni import refine
from deep_native_slice import add_impact, neighborhood
from deep_native_syntax import analyze


LANGUAGES = {'rust': b'.rs', 'kotlin': b'.kt'}
MODULES = ('deep_native_baseline', 'deep_native_syntax', 'deep_native_slice',
           'deep_jni', 'deep_jvm', 'deep_evidence', 'deep_mir', 'deep_flow', 'deep_structure')


def git(*args):
    return subprocess.check_output(['git', '--no-replace-objects', *args])


def generator():
    identity = {}
    for name in MODULES:
        path = Path(__file__).with_name(name + '.py')
        actual = digest(path)
        if name != 'deep_structure':
            loaded = getattr(sys.modules.get(name), '__deep_source_sha256__', actual)
            if loaded != actual:
                raise ValueError('generator changed during import')
        identity[path.name] = actual
    identity['python'] = [sys.implementation.name, *sys.version_info]
    return identity


def cached_analysis(parser, path, oid, cache, profile):
    key = hashlib.sha256(b'\0'.join((profile, path, oid))).hexdigest()
    dest = cache / key if cache else None
    if dest and dest.is_file():
        try:
            data = dest.read_bytes()
            if hashlib.sha256(data[64:]).hexdigest().encode() == data[:64]:
                return json.loads(data[64:])
        except (ValueError, OSError):
            pass
    result = analyze(parser, os.fsdecode(path), git('cat-file', 'blob', oid))
    if dest:
        payload = json.dumps(result).encode()
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as stream:
            stream.write(hashlib.sha256(payload).hexdigest().encode() + payload)
        os.replace(stream.name, dest)
    return result


def measure(language, sources, cache, identity, versions):
    result = dict(functions=[], calls=[], first_error_per_file=[], boundaries=[],
                  files=len(sources), sources={os.fsdecode(p): oid.decode() for p, oid in sources})
    try:
        ts = import_module('tree_sitter')
        grammar = import_module('tree_sitter_' + language)
        parser = ts.Parser(ts.Language(grammar.language()))
        for package in ('tree-sitter', 'tree-sitter-' + language):
            versions[package] = version(package)
    except (ImportError, OSError, ValueError, AttributeError, TypeError) as error:
        result.update(status='unavailable', error=type(error).__name__, parsed_without_errors=0)
        return result
    profile = json.dumps([identity, versions, language], sort_keys=True).encode()
    for path, oid in sources:
        row = cached_analysis(parser, path, oid, cache, profile)
        base = len(result['functions'])
        result['functions'].extend(row['functions'])
        result['calls'].extend(dict(c, caller=c['caller'] + base) for c in row['calls'])
        result['first_error_per_file'].extend(row['failures'])
        if row.get('unresolved_exports'):
            result.setdefault('unresolved_exports', []).extend(row['unresolved_exports'])
        result['boundaries'].extend(dict(c, caller=c['caller'] + base) for c in row['boundaries'])
    by_name = defaultdict(list)
    for i, f in enumerate(result['functions']):
        by_name[f['name']].append(i)
    for call in result['calls']:
        matches = by_name.get(call['spelling'], [])
        call.update(resolution='ambiguous' if len(matches) > 1 else
                    'lexical_candidate' if matches else 'unresolved',
                    candidate_count=len(matches), candidates=matches[:16])
    errors = len(result['first_error_per_file'])
    result.update(status='partial' if errors else 'syntax', parsed_without_errors=len(sources) - errors)
    return result


def build(sha, cache, evidence, profile, listings):
    identity = generator()
    tree = []
    for entry in git('ls-tree', '-rz', sha).split(b'\0'):
        if not entry:
            continue
        meta, path = entry.split(b'\t', 1)
        mode, kind, oid = meta.split()
        if kind == b'blob' and mode.startswith(b'100'):
            tree.append((path, oid))
    graph = dict(schema=2, revision=sha, generator=identity, versions={},
                 positions='1-based lines; 0-based UTF-16 columns and offsets; byte is UTF-8')
    for language, suffix in LANGUAGES.items():
        sources = [(path, oid) for path, oid in tree if path.endswith(suffix)]
        graph[language] = measure(language, sources, cache, identity, graph['versions'])
    if evidence:
        listings = apply(graph, evidence, profile,
                         read_blob=lambda oid: git('cat-file', 'blob', oid))
    semantic_scope(graph)
    refine(graph, listings)
    summarize(graph)
    for language in LANGUAGES:
        data = graph[language]
        data['resolutions'] = dict(Counter(call['resolution'] for call in data['calls']))
    if generator() != identity:
        raise ValueError('generator changed during analysis')
    return graph


def changed(before, after, *, syntax=True):
    files = {}
    for language in LANGUAGES:
        a, b = before[language]['sources'], after[language]['sources']
        files[language] = sorted(k for k in a.keys() | b.keys() if a.get(k) != b.get(k))

    def links(g):
        return {(g['kotlin']['functions'][link['kotlin']]['path'],
                 g['rust']['functions'][link['rust']]['path'],
                 g['rust']['functions'][link['rust']]['name']) for link in g['jni_candidates']
                if not link.get('name_only')}

    old, new = links(before), links(after)
    delta = dict(base=before['revision'], revision=after['revision'], changed_files=files,
                 added_jni=sorted(new - old), removed_jni=sorted(old - new),
                 generator=after['generator'], versions=after['versions'], candidate_only=True)
    # Semantic diffs already account for parser coverage in their byte budget.
    if syntax:
        delta['parser_status'] = syntax_status(before, after)
    return delta


def syntax_status(before, after):
    return {
        side: {
            language: {key: graph[language][key]
                       for key in ('status', 'error', 'files', 'parsed_without_errors', 'first_error_per_file')
                       if key in graph[language]}
            for language in LANGUAGES
        }
        for side, graph in (('before', before), ('after', after))
    }


def _declaration_texts(graph, files):
    # Offsets are UTF-16 units, not byte indices. Read committed blobs only
    # for changed paths; line shifts and index renumbering are not changes.
    identities = {}
    for language, paths in files.items():
        wanted = set(paths)
        grouped = defaultdict(list)
        for index, fn in enumerate(graph[language]['functions']):
            if fn['path'] in wanted:
                grouped[fn['path']].append((index, fn))
        for path, declarations in grouped.items():
            oid = graph[language]['sources'][path]
            source = git('cat-file', 'blob', oid).decode().encode('utf-16-le')
            for index, fn in declarations:
                text = source[2 * fn['start']:2 * fn['end']]
                identities[language, index] = (path, hashlib.sha256(text).digest())
    return identities


def _impact_sides(before, after, files):
    def configuration(graph):
        evidence = {k: v for k, v in graph['evidence'].items() if k != 'sha256'}
        return (graph['schema'], graph['generator'], graph['versions'], evidence,
                graph.get('cargo'), graph['rust'].get('lsif_tool'))

    if configuration(before) != configuration(after):
        raise ValueError('incompatible compiler evidence or build configuration for diff')
    # Added/deleted source files are legitimate. A switch between still-present
    # Kotlin source sets is not comparable even if a profile name was reused.
    a, b = before['kotlin'], after['kotlin']
    shared = a['sources'].keys() & b['sources'].keys()
    if shared & set(a.get('k2_files', ())) != shared & set(b.get('k2_files', ())):
        raise ValueError('incomparable K2 source coverage for diff')
    old = _declaration_texts(before, files)
    new = _declaration_texts(after, files)
    old_texts, new_texts = set(old.values()), set(new.values())
    return {'after': (after, [key for key, text in new.items() if text not in old_texts]),
            'before': (before, [key for key, text in old.items() if text not in new_texts])}


def snapshot():
    if git('rev-parse', '--show-prefix').strip():
        raise ValueError('run from repository root')
    if git('status', '--porcelain=v1', '--untracked-files=no'):
        raise ValueError('tracked source or index differs from HEAD')
    return git('rev-parse', 'HEAD').decode().strip()


def run(args):
    sha = snapshot()
    if args.artifact:
        if args.incremental or args.verify or args.diff:
            raise ValueError('artifact verification requires an uncached graph')
        if args.symbol:
            args.revision = args.revision or sha
        else:
            args.verify = args.artifact
    if args.command == 'targeted-deep' and (not args.artifact or not args.symbol):
        raise ValueError('targeted-deep requires --artifact and --symbol')
    if args.command == 'verify' and not args.verify:
        raise ValueError('verify requires --artifact')
    if args.command == 'repository-deep' and (args.verify or args.symbol or args.diff):
        raise ValueError('repository-deep requires full graph mode')
    if args.symbol is not None and args.revision != sha:
        raise ValueError('missing or stale revision')
    if args.verify and args.incremental:
        raise ValueError('--verify requires a full uncached graph')
    if bool(args.profile) != bool(args.evidence):
        raise ValueError('supply both --profile and --evidence')
    if args.base_evidence and not (args.diff and args.evidence):
        raise ValueError('--base-evidence requires --diff, --evidence and --profile')
    if args.diff and (args.javap or (args.evidence and not args.base_evidence)):
        raise ValueError('diff requires source-only inputs or paired compiler evidence')
    if args.base_evidence and args.direction == 'out':
        raise ValueError('semantic diff follows incoming references only')
    cache = None
    if args.incremental:
        cache = Path(os.fsdecode(git('rev-parse', '--absolute-git-dir').rstrip(b'\n'))) / 'deep-native-cache'
        if cache.is_symlink():
            raise ValueError('unsafe cache directory')
        cache.mkdir(mode=0o700, exist_ok=True)
    graph = build(sha, cache, args.evidence, args.profile, [p.read_bytes() for p in args.javap])
    if args.diff:
        if len(args.diff) != len(sha) or any(c not in '0123456789abcdef' for c in args.diff):
            raise ValueError('expected full base SHA')
        base = git('rev-parse', '--verify', args.diff + '^{commit}').decode().strip()
        previous = build(base, cache, args.base_evidence, args.profile, [])
        delta = changed(previous, graph, syntax=not args.base_evidence)
        if args.base_evidence:
            sides = _impact_sides(previous, graph, delta['changed_files'])
            add_impact(delta, sides, args.hops, args.max_nodes, args.max_edges, args.max_bytes)
        graph = delta
    if args.artifact and args.symbol:
        if args.artifact.read_bytes() != (json.dumps(graph, indent=2) + '\n').encode():
            raise ValueError('cannot slice stale or altered artifact')
    if args.symbol is not None:
        graph = neighborhood(graph, args.symbol, args.hops, args.max_nodes,
                             args.max_edges, args.max_bytes, args.direction)
    if snapshot() != sha:
        raise ValueError('HEAD changed during analysis')
    encoded = (json.dumps(graph, separators=(',', ':')) if args.symbol or args.base_evidence
               else json.dumps(graph, indent=2))
    if args.verify:
        if args.verify.read_bytes() != (encoded + '\n').encode():
            raise ValueError('native graph differs from fresh rebuild')
        return json.dumps({'status': 'matches_rebuild', 'revision': sha})
    return encoded


def main(argv=None, command=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.set_defaults(command=command)
    parser.add_argument('--repo', type=Path, default=Path('.'))
    parser.add_argument('--artifact', type=Path, help='verify before slicing (full rebuild)')
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--symbol', help='revision-local ID, e.g. kotlin:10')
    mode.add_argument('--verify', type=Path, help='compare full JSON with a fresh rebuild')
    mode.add_argument('--diff', help='compare source blobs and JNI candidates to base SHA')
    parser.add_argument('--base-evidence', type=Path,
                        help='pinned base manifest for incoming semantic impact with --diff')
    parser.add_argument('--revision', help='required full HEAD SHA for --symbol')
    parser.add_argument('--hops', type=int, choices=range(4), default=1)
    parser.add_argument('--direction', choices=('in', 'out', 'both'), default='both')
    parser.add_argument('--max-nodes', type=int, default=80)
    parser.add_argument('--max-edges', type=int, default=160)
    parser.add_argument('--max-bytes', type=int, default=65536)
    source = parser.add_mutually_exclusive_group()
    source.add_argument('--javap', type=Path, action='append', default=[],
                        help='external javap -p -s -c listing (revision not verified)')
    source.add_argument('--evidence', type=Path, help='trusted offline compiler manifest')
    parser.add_argument('--profile', help='expected producer build profile')
    parser.add_argument('--incremental', action='store_true',
                        help='reuse trusted per-blob syntax rows in the local Git directory')
    args = parser.parse_args(argv)
    try:
        if sys.implementation.name != 'cpython' or sys.version_info[:2] not in ((3, 12), (3, 13), (3, 14)):
            raise ValueError('native-deep requires CPython 3.12–3.14')
        for option in ('verify', 'artifact', 'evidence', 'base_evidence'):
            value = getattr(args, option)
            if value is not None:
                setattr(args, option, value.absolute())
        args.javap = [path.absolute() for path in args.javap]
        with contextlib.chdir(args.repo):
            print(run(args))
    except (ValueError, OSError, TypeError, KeyError, IndexError, subprocess.CalledProcessError) as exc:
        parser.error(str(exc))


if __name__ == '__main__':
    main()
