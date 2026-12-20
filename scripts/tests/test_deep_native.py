"""Native profile integration checks, including degradation without optional wheels."""
import base64
import hashlib
import importlib.util
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPTS = Path(__file__).resolve().parents[1]
CLI = SCRIPTS / 'deep_structure.py'
HAS_PARSERS = all(importlib.util.find_spec(n) for n in (
    'tree_sitter', 'tree_sitter_kotlin', 'tree_sitter_rust'))


BRIDGE_OWNER = 'io/github/tinmachine/eidolon/NativeBridge'
BRIDGE_PREFIX = 'Java_' + BRIDGE_OWNER.replace('/', '_') + '_'
DESTROY = BRIDGE_PREFIX + 'nativeDestroy'
STATUS_RULE = '''macro_rules! status_entry {
    ($name:ident, $method:ident) => {
        #[unsafe(no_mangle)]
        pub extern "system" fn $name<'a>(
            mut env: EnvUnowned<'a>,
            _: JClass<'a>,
            handle: jlong,
        ) -> jint {
            env.with_env(|_| -> jni::errors::Result<i32> { Ok(global().$method(handle) as i32) })
                .resolve_with::<BridgePolicy, _>(|| handle)
        }
    };
}
'''
STATUS_CALL = f'status_entry!(\n    {DESTROY},\n    destroy\n);\n'
STATUS_DIRECT = ('#[unsafe(no_mangle)]\npub extern "system" fn ' + DESTROY
                 + '(_: EnvUnowned, _: JClass, handle: jlong) -> jint { 0 }\n')


def k2_row(*fields):
    return b'\t'.join(base64.b64encode(str(field).encode()) for field in fields) + b'\n'


class Native(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = Path(tmp.name)
        self.git('init', '-q')
        (self.repo / 'b.rs').write_text('pub fn b() { a(); }\n')
        self.rev = self.commit()

    def git(self, *args):
        return subprocess.check_output(['git', '-C', self.repo, *args]).decode().strip()

    def commit(self):
        self.git('add', '.')
        self.git('-c', 'user.name=Deep', '-c', 'user.email=test@example.invalid',
                 'commit', '-qm', 'fixture')
        return self.git('rev-parse', 'HEAD')

    def cli(self, *args, ok=True, isolated=False, without=None, error=None):
        command = [sys.executable, *(['-S'] if isolated else [])]
        if without is not None:
            command += ['-c',
                        'import runpy, sys; from pathlib import Path; '
                        'sys.modules[sys.argv.pop(1)] = None; '
                        'script = sys.argv.pop(1); '
                        'sys.path.insert(0, str(Path(script).parent)); '
                        'runpy.run_path(script, run_name="__main__")', without]
        proc = subprocess.run([*command, CLI, 'native-deep', *args], cwd=self.repo,
                              capture_output=True)
        self.assertEqual(proc.returncode, 0 if ok else 2, proc.stderr)
        if error is not None:
            self.assertIn(error.encode(), proc.stderr)
        return proc.stdout

    def test_missing_parsers_do_not_claim_empty_success(self):
        graph = json.loads(self.cli(isolated=True))
        self.assertEqual(graph['rust']['files'], 1)
        self.assertEqual(graph['rust']['status'], 'unavailable')

    def test_aliases_and_tracked_changes(self):
        def run(command, *options):
            return subprocess.run([sys.executable, CLI, command, '--native', '--repo', self.repo,
                                   *options], capture_output=True)
        full = run('repository-deep')
        self.assertEqual(full.returncode, 0, full.stderr)
        artifact = self.repo / '.git' / 'full'
        artifact.write_bytes(full.stdout)
        self.assertEqual(run('verify', '--artifact', artifact).returncode, 0)
        if HAS_PARSERS:
            args = ['--artifact', artifact, '--symbol', 'rust:0']
            self.assertEqual(run('targeted-deep', *args).returncode, 0)
            artifact.write_bytes(b'{}')
            self.assertNotEqual(run('targeted-deep', *args).returncode, 0)
        (self.repo / 'b.rs').write_text('fn changed() {}')
        self.assertNotEqual(run('repository-deep').returncode, 0)

    def write_evidence(self, rev, profile, inputs, directory):
        directory.mkdir(parents=True, exist_ok=True)
        hashes = {}
        for name, payload in inputs.items():
            (directory / name).write_bytes(payload)
            hashes[name] = hashlib.sha256(payload).hexdigest()
        manifest = directory / 'manifest.json'
        manifest.write_text(json.dumps(dict(schema=1, revision=rev, profile=profile,
            producer=dict(fixture=profile), inputs=hashes)))
        return manifest

    def compiler_fixture(self, rev, profile, inputs, *options):
        manifest = self.write_evidence(rev, profile, inputs, self.repo / '.git')
        return json.loads(self.cli('--incremental', '--profile', profile,
                                   '--evidence', manifest, *options))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_semantic_diff_tracks_overload_witnesses_and_rejects_stale_profiles(self):
        tests = 'src/androidTest/Use.kt'
        (self.repo / tests).parent.mkdir(parents=True)
        (self.repo / tests).write_text('fun checkVia() = via()\nfun guessed() = pick(1)\n')
        callers = 'fun via() = pick(1)\nfun untouched() = pick("s")\n'
        (self.repo / 'Main.kt').write_text(callers)
        prefix = 'fun pick(x: String) = x\n'

        def revision(label, extra, body):
            lib = extra + prefix + 'fun pick(x: Int) = ' + body + '\n'
            (self.repo / 'Lib.kt').write_text(lib)
            rev = self.commit()
            first, second = callers.index('pick'), callers.rindex('pick')
            site = (self.repo / tests).read_text().index('via()')
            observations = (k2_row('file', 'Lib.kt') + k2_row('file', 'Main.kt')
                + k2_row('file', tests)
                + k2_row('call', 'Main.kt', first, first + 7, 'Lib.kt',
                         len(extra + prefix), 'pick', 'kotlin.Int', 'false', first + 5)
                + k2_row('call', 'Main.kt', second, second + 9, 'Lib.kt',
                         len(extra), 'pick', 'kotlin.String', 'false', second + 5)
                + k2_row('call', tests, site, site + 5, 'Main.kt', 0,
                         'via', '', 'false', ''))
            inputs = {'kotlin.tsv': observations, 'kotlin.tsv.classpath': b'a' * 64}
            manifest = self.write_evidence(rev, 'debug', inputs, self.repo / '.git' / label)
            return rev, manifest, inputs

        old, base, old_inputs = revision('old', '', '1')
        head, current, inputs = revision('new', 'fun added() = 7\n', '2')
        opts = ['--diff', old, '--base-evidence', base, '--evidence', current,
                '--profile', 'debug']
        raw = self.cli(*opts, '--hops', '2')
        self.assertEqual(raw, self.cli(*opts, '--hops', '2', '--incremental'))
        self.assertEqual(raw, self.cli(*opts, '--hops', '2', '--incremental'))
        delta = json.loads(raw)
        self.assertEqual(delta['changed_files']['kotlin'], ['Lib.kt'])
        impact = delta['semantic_impact']
        self.assertFalse(impact['truncated'])
        for side, rev, line in [('before', old, 2), ('after', head, 3)]:
            data = impact[side]
            self.assertEqual(data['revision'], rev)
            self.assertEqual(data['evidence']['profile'], 'debug')
            self.assertEqual(data['reference_gaps']['k2_call_missing'], 1)
            self.assertEqual(data['semantic_scope']['rust']['reference_unknown'], 'lsif_not_supplied')
            direct, indirect = data['paths']
            self.assertFalse(direct['test_candidate'])
            self.assertEqual(direct['changed']['path'], 'Lib.kt')
            self.assertEqual(direct['changed']['line'], line)
            self.assertEqual(direct['steps'][0]['result_type'], 'kotlin.Int')
            self.assertEqual(direct['steps'][0]['column'], callers.index('pick'))
            self.assertEqual(indirect['changed'], direct['changed'])
            self.assertTrue(indirect['test_candidate'])
            self.assertEqual(indirect['test_basis'], 'path')
            self.assertEqual([(s['caller']['name'], s['line'], s['resolution'])
                              for s in indirect['steps']],
                             [('checkVia', 1, 'k2_ir_reference'), ('via', 1, 'k2_ir_reference')])
            self.assertEqual(indirect['steps'][0]['caller']['path'], tests)
            self.assertEqual(indirect['steps'][0]['type_unknown'], 'empty_ir_result_type')
            self.assertEqual(indirect['steps'][1:], direct['steps'])
        def displayed_counts(report):
            nodes = set()
            edges = 0
            for side in ('before', 'after'):
                for path in report[side]['paths']:
                    nodes.add((side, path['changed']['symbol']))
                    for step in path['steps']:
                        nodes.add((side, step['caller']['symbol']))
                        # A shared suffix counts once per displayed path.
                        edges += 1
            return {'nodes': len(nodes), 'edges': edges}

        self.assertEqual(displayed_counts(impact), {'nodes': 6, 'edges': 6})
        for bound, value, reason in [('--max-nodes', '1', 'nodes'),
                                     ('--max-nodes', '3', 'nodes'),
                                     ('--max-edges', '1', 'edges'),
                                     ('--max-edges', '2', 'edges'),
                                     ('--max-bytes', str(len(raw) - 100), 'bytes')]:
            with self.subTest(bound=bound):
                limited = self.cli(*opts, '--hops', '2', bound, value)
                if bound == '--max-bytes':
                    self.assertLessEqual(len(limited), int(value))
                report = json.loads(limited)['semantic_impact']
                self.assertTrue(report['truncated'])
                self.assertTrue(report['truncated_by'][reason])
                if reason in ('nodes', 'edges'):
                    self.assertLessEqual(displayed_counts(report)[reason], int(value))
                if bound == '--max-edges' and value == '2':
                    # The direct path costs one step; adding the indirect path costs two more.
                    self.assertEqual(report['after']['paths'], impact['after']['paths'][:1])
        shallow = json.loads(self.cli(*opts, '--hops', '1'))['semantic_impact']
        self.assertTrue(shallow['truncated_by']['hops'])
        self.assertFalse(any(p['test_candidate'] for p in shallow['after']['paths']))
        missing = {'without': 'tree_sitter_rust'}
        partial_raw = self.cli(*opts, '--hops', '2', **missing)
        self.assertEqual(partial_raw, self.cli(*opts, '--hops', '2', '--incremental', **missing))
        partial_delta = json.loads(partial_raw)
        partial = partial_delta['semantic_impact']
        self.assertFalse(partial['truncated'])
        for side in ('before', 'after'):
            self.assertEqual(partial[side]['coverage'], {'rust': 'unavailable', 'kotlin': 'syntax'})
            self.assertEqual(partial[side]['parser_errors'], {'rust': 'ModuleNotFoundError'})
            self.assertEqual(partial[side]['paths'], impact[side]['paths'])
        # The semantic report echoes max_bytes. Account for its decimal width
        # when computing the exact budget, then compare every other field unchanged.
        default_budget = partial['max_bytes']
        exact_budget = len(partial_raw) + len(str(len(partial_raw))) - len(str(default_budget))
        expected = partial_delta | {'semantic_impact': partial | {'max_bytes': exact_budget}}
        exact = self.cli(*opts, '--hops', '2', '--max-bytes', str(exact_budget), **missing)
        self.assertEqual(len(exact), exact_budget)
        self.assertEqual(exact, (json.dumps(expected, separators=(',', ':')) + '\n').encode())
        budget = exact_budget - 1
        bounded = self.cli(*opts, '--hops', '2', '--max-bytes', str(budget), **missing)
        self.assertLessEqual(len(bounded), budget)
        report = json.loads(bounded)['semantic_impact']
        self.assertTrue(report['truncated_by']['bytes'])
        self.assertEqual(report['max_bytes'], budget)
        self.assertEqual(report['after']['paths'], partial['after']['paths'])
        self.assertEqual(report['before']['paths'], partial['before']['paths'][:-1])
        for side in ('before', 'after'):
            self.assertEqual(report[side]['parser_errors'], partial[side]['parser_errors'])
        self.cli(*opts, '--max-bytes', '1024', ok=False,
                 error='byte budget smaller than diff and provenance')
        self.cli('--diff', old, '--evidence', current, '--profile', 'debug', ok=False)
        self.cli('--diff', old, '--base-evidence', current, '--evidence', current,
                 '--profile', 'debug', ok=False)
        self.cli(*opts[:-1], 'release', ok=False)
        for label, different in [
                ('classpath', old_inputs | {'kotlin.tsv.classpath': b'b' * 64}),
                ('source_set', old_inputs | {'kotlin.tsv': k2_row('file', 'Lib.kt')}),
                ('missing_input', {'kotlin.tsv': old_inputs['kotlin.tsv']})]:
            with self.subTest(label=label):
                other = self.write_evidence(old, 'debug', different, self.repo / '.git' / label)
                self.cli('--diff', old, '--base-evidence', other, '--evidence', current,
                         '--profile', 'debug', ok=False)
        # The established aliases still rebuild the same evidence-backed graph.
        def alias(command, *args):
            return subprocess.run([sys.executable, CLI, command, '--native', '--repo', self.repo,
                                   '--profile', 'debug', '--evidence', current, *args],
                                  capture_output=True)
        full = alias('repository-deep')
        self.assertEqual(full.returncode, 0, full.stderr)
        self.assertEqual(full.stdout, self.cli('--profile', 'debug', '--evidence', current,
                                                '--incremental'))
        artifact = self.repo / '.git' / 'observed.json'
        artifact.write_bytes(full.stdout)
        self.assertEqual(alias('verify', '--artifact', artifact).returncode, 0)
        symbol = impact['after']['paths'][0]['changed']['symbol']
        targeted = alias('targeted-deep', '--artifact', artifact, '--symbol', symbol,
                         '--direction', 'in', '--hops', '2')
        self.assertEqual(targeted.returncode, 0, targeted.stderr)
        sliced = json.loads(targeted.stdout)
        self.assertFalse(sliced['slice_truncated'])
        limited = alias('targeted-deep', '--artifact', artifact, '--symbol', symbol,
                        '--direction', 'in', '--hops', '1')
        self.assertEqual(limited.returncode, 0, limited.stderr)
        one_hop = json.loads(limited.stdout)
        self.assertTrue(one_hop['slice_truncated'])
        self.assertEqual(len(one_hop['edges']), 1)
        self.assertEqual({n['name'] for n in one_hop['nodes'].values()}, {'pick', 'via'})
        self.assertFalse(any(n['test_candidate'] for n in one_hop['nodes'].values()))
        self.assertEqual(len(sliced['edges']), 2)
        self.assertEqual({e['resolution'] for e in sliced['edges']}, {'k2_ir_reference'})
        self.assertEqual([n['name'] for n in sliced['nodes'].values() if n['test_candidate']],
                         ['checkVia'])
        self.write_evidence(head, 'debug', inputs | {'kotlin.tsv.classpath': b'c' * 64},
                            current.parent)
        self.assertNotEqual(alias('verify', '--artifact', artifact).returncode, 0)
        self.assertNotEqual(alias('targeted-deep', '--artifact', artifact,
                                  '--symbol', symbol).returncode, 0)

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_external_without_jni_name_is_not_a_path_test(self):
        (self.repo / 'BridgeTest.kt').write_text(
            'object B {\n @JvmStatic external fun f(): Int\n}\nfun smoke() = B.f()\n')
        rev = self.commit()
        args = ['--revision', rev, '--symbol', 'kotlin:0', '--direction', 'both']
        raw = self.cli(*args, '--hops', '1')
        self.assertEqual(raw, self.cli(*args, '--hops', '1', '--incremental'))
        sliced = json.loads(raw)
        external = sliced['nodes']['kotlin:0']
        self.assertEqual(external['name'], 'f')
        self.assertTrue(external['external'])
        self.assertNotIn('jni_name', external)
        self.assertFalse(external['test_candidate'])
        caller = sliced['nodes']['kotlin:1']
        self.assertEqual(caller['name'], 'smoke')
        self.assertTrue(caller['test_candidate'])
        self.assertEqual(len(sliced['edges']), 1)
        self.assertFalse(sliced['slice_truncated'])
        root_only = json.loads(self.cli(*args, '--hops', '0'))
        self.assertTrue(root_only['slice_truncated'])
        self.assertFalse(root_only['edges'])
        self.assertEqual(list(root_only['nodes']), ['kotlin:0'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_semantic_diff_rust_test_and_static_jni_require_reference_evidence(self):
        kotlin = ('package demo\nobject B {\n @JvmStatic external fun f(): Int\n}\n'
                  'fun smoke() = B.f()\n')
        (self.repo / 'BridgeTest.kt').write_text(kotlin)
        site = kotlin.index('f()', kotlin.index('fun smoke'))
        ir = (k2_row('file', 'BridgeTest.kt')
              + k2_row('call', 'BridgeTest.kt', site, site + 3, 'BridgeTest.kt',
                       kotlin.index('fun f'), 'f', 'kotlin.Int', 'false', site - 2))
        listing = (b'class demo.B {\n  public static native int f();\n'
                   b'    descriptor: ()I\n}\n')
        wrapper = ('#[unsafe(no_mangle)]\n'
                   'pub extern "system" fn Java_demo_B_f(_: EnvUnowned, _: JClass) -> jint { a() }\n'
                   '#[test]\nfn verify_a() { a(); }\n')
        rows = [dict(label='metaData', projectRoot='file:///x', version='0.5.0',
                     positionEncoding='utf-16', toolInfo=dict(name='rust-analyzer')),
                dict(label='document', id=10, uri='file:///x/a.rs')]
        for line, col in [(1, 3), (3, wrapper.splitlines()[1].index('a()')),
                          (5, wrapper.splitlines()[3].rindex('a()'))]:
            rows.append(dict(label='range', id=line, start=dict(line=line - 1, character=col)))
        for role, ids in [('definitions', [1]), ('references', [3, 5])]:
            rows.append(dict(label='item', document=10, outV=20, property=role, inVs=ids))
        inputs = {'host.lsif': ''.join(json.dumps(row) + '\n' for row in rows).encode(),
                  'kotlin.tsv': ir, 'bridge.javap': listing}
        revisions = []
        for value in (1, 2):
            (self.repo / 'a.rs').write_text(f'fn a() -> jint {{ {value} }}\n' + wrapper)
            revisions.append(self.commit())
        for label, evidence, expected in [
                ('listed', inputs, True),
                ('instance', inputs | {'bridge.javap': listing.replace(b'static ', b'')}, False),
                ('name_only', {k: v for k, v in inputs.items() if k != 'bridge.javap'}, False)]:
            with self.subTest(label=label):
                base, current = [self.write_evidence(rev, 'host-debug', evidence,
                                 self.repo / '.git' / label / rev) for rev in revisions]
                args = ['--diff', revisions[0], '--base-evidence', base, '--evidence', current,
                        '--profile', 'host-debug', '--hops', '3']
                raw = self.cli(*args)
                self.assertEqual(raw, self.cli(*args, '--incremental'))
                report = json.loads(raw)['semantic_impact']
                for side in ('before', 'after'):
                    data = report[side]
                    self.assertEqual(data['changed_declarations'], 1)
                    self.assertEqual(data['reference_gaps']['lsif_file_missing'], 1)
                    candidates = {p['steps'][0]['caller']['name']: p for p in data['paths']
                                  if p['test_candidate']}
                    self.assertEqual(set(candidates), {'verify_a', 'smoke'} if expected
                                     else {'verify_a'})
                    direct = candidates['verify_a']
                    self.assertEqual(direct['test_basis'], '#[test]')
                    self.assertEqual(direct['changed']['line'], 1)
                    self.assertEqual(direct['steps'][0]['line'], 5)
                    self.assertEqual(direct['steps'][0]['type_unknown'],
                                     'lsif_result_type_not_imported')
                    self.assertFalse(any(p['steps'][0]['caller']['name'] == 'b'
                                         for p in data['paths']))
                    if expected:
                        steps = candidates['smoke']['steps']
                        self.assertEqual([(s['resolution'], s['line']) for s in steps],
                                         [('k2_ir_reference', 5), ('short_name_candidate', 3),
                                          ('rust_analyzer_reference', 3)])
                        self.assertEqual(steps[1]['site_kind'], 'jni_declaration')
                        self.assertEqual(steps[1]['descriptor'], '()I')
                        self.assertEqual(candidates['smoke']['test_basis'], 'path')
                        bridge, = [p for p in data['paths']
                                   if p['steps'][0]['caller']['name'] == 'f']
                        self.assertEqual(bridge['steps'], steps[1:])
                        self.assertFalse(bridge['test_candidate'])
                        self.assertIsNone(bridge['test_basis'])

    def test_unavailable_parsers_do_not_reuse_cached_jni(self):
        self.status_fixture(STATUS_DIRECT)
        normal = self.cli('--incremental')
        isolated = self.cli(isolated=True)
        self.assertEqual(isolated, self.cli('--incremental', isolated=True))
        partial = json.loads(isolated)
        for language, count in [('rust', 2), ('kotlin', 1)]:
            with self.subTest(language=language):
                self.assertEqual(partial[language]['files'], count)
                self.assertEqual(partial[language]['status'], 'unavailable')
                self.assertFalse(partial[language].get('functions'))
        self.assertFalse(partial.get('jni_candidates'))
        if HAS_PARSERS:
            self.assertEqual(len(json.loads(normal)['jni_candidates']), 1)
            artifact = self.repo / '.git' / 'with-parsers.json'
            artifact.write_bytes(normal)
            self.cli('--verify', artifact, isolated=True, ok=False)
        self.assertEqual(normal, self.cli('--incremental'))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_one_missing_parser_preserves_other_language_and_invalidates_artifact(self):
        (self.repo / 'Use.kt').write_text('fun leaf() = 1\nfun useLeaf() = leaf()\n')
        rev = self.status_fixture(STATUS_DIRECT)
        full = self.cli()
        self.assertEqual(full, self.cli('--incremental'))
        self.assertEqual(len(json.loads(full)['jni_candidates']), 1)
        missing = {'without': 'tree_sitter_rust'}
        partial = self.cli(**missing)
        self.assertEqual(partial, self.cli('--incremental', **missing))
        graph = json.loads(partial)
        self.assertEqual(graph['revision'], rev)
        self.assertEqual(graph['rust']['sources'], json.loads(full)['rust']['sources'])
        self.assertEqual(graph['rust']['status'], 'unavailable')
        self.assertEqual(graph['rust']['error'], 'ModuleNotFoundError')
        self.assertFalse(graph['rust']['functions'])
        self.assertFalse(graph['jni_candidates'])
        self.assertEqual(graph['kotlin']['status'], 'syntax')
        caller, = [i for i, fn in enumerate(graph['kotlin']['functions']) if fn['name'] == 'useLeaf']
        symbol = f'kotlin:{caller}'
        artifact = self.repo / '.git' / 'partial-index.json'
        artifact.write_bytes(full)
        args = ('--artifact', artifact, '--symbol', symbol, '--direction', 'out')
        self.cli(*args)
        self.cli(*args, **missing, ok=False, error='cannot slice stale or altered artifact')
        artifact.write_bytes(partial)
        raw = self.cli(*args, **missing)
        result = json.loads(raw)
        self.assertEqual(result['coverage'], {'rust': 'unavailable', 'kotlin': 'syntax'})
        self.assertEqual(result['parser_errors'], {'rust': 'ModuleNotFoundError'})
        edge, = result['edges']
        self.assertEqual(edge['source'], symbol)
        self.assertEqual(result['nodes'][edge['target']]['name'], 'leaf')
        self.assertFalse(result['slice_truncated'])
        # Include the final newline and the parser diagnostic in the byte budget.
        self.assertEqual(raw, self.cli(*args, '--max-bytes', str(len(raw)), **missing))
        budget = len(raw) - 1
        bounded = self.cli(*args, '--max-bytes', str(budget), **missing)
        self.assertLessEqual(len(bounded), budget)
        limited = json.loads(bounded)
        self.assertTrue(limited['slice_truncated'])
        self.assertEqual(limited['parser_errors'], result['parser_errors'])
        self.assertEqual(list(limited['nodes']), [symbol])
        self.assertFalse(limited['edges'])
        # A hop cutoff makes the root-only JSON one byte shorter than a
        # complete root-only slice. Accept only the final size of each.
        for root, truncated in [(symbol, True), (edge['target'], False)]:
            with self.subTest(root=root):
                root_args = ('--artifact', artifact, '--symbol', root, '--direction', 'out',
                             '--hops', '0')
                root_raw = self.cli(*root_args, **missing)
                root_slice = json.loads(root_raw)
                self.assertIs(root_slice['slice_truncated'], truncated)
                self.assertEqual(list(root_slice['nodes']), [root])
                self.assertFalse(root_slice['edges'])
                self.assertEqual(root_slice['parser_errors'], result['parser_errors'])
                self.assertEqual(root_raw, self.cli(*root_args, '--max-bytes',
                                                    str(len(root_raw)), **missing))
                self.cli(*root_args, '--max-bytes', str(len(root_raw) - 1), **missing,
                         ok=False, error='byte budget smaller than root and provenance')
        self.assertEqual(full, self.cli('--incremental'))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_incremental_rebuilds_row_with_bad_checksum(self):
        full = self.cli()
        self.assertEqual(full, self.cli('--incremental'))
        row, = (self.repo / '.git' / 'deep-native-cache').iterdir()
        original = row.read_bytes()
        # Valid JSON with the wrong checksum must not replace a parsed row.
        row.write_bytes(original[:64] + b'{}')
        self.assertEqual(full, self.cli('--incremental'))
        self.assertEqual(row.read_bytes(), original)
        self.assertEqual(full, self.cli('--incremental'))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_incremental_move_and_delete_rebind_jni_and_reject_old_artifact(self):
        self.status_fixture(STATUS_DIRECT)
        artifact = self.repo / '.git' / 'indexed.json'

        def rebuild():
            full = self.cli()
            self.assertEqual(full, self.cli('--incremental'))
            self.assertEqual(full, self.cli('--incremental'))
            return full

        def target():
            return subprocess.run([sys.executable, CLI, 'targeted-deep', '--native',
                                   '--repo', self.repo, '--artifact', artifact,
                                   '--symbol', 'kotlin:0', '--direction', 'out'],
                                  capture_output=True)

        original = 'native/android/src/bridge.rs'
        artifact.write_bytes(rebuild())
        first = target()
        self.assertEqual(first.returncode, 0, first.stderr)
        self.assertEqual(len(json.loads(first.stdout)['edges']), 1)
        # The blob is unchanged, but its path and position in the Rust index change.
        moved = self.repo / 'a.rs'
        (self.repo / original).rename(moved)
        self.commit()
        current = rebuild()
        self.cli('--verify', artifact, ok=False)
        stale = target()
        self.assertNotEqual(stale.returncode, 0)
        self.assertNotIn(b'Traceback', stale.stderr)
        artifact.write_bytes(current)
        self.cli('--verify', artifact)
        fresh = target()
        self.assertEqual(fresh.returncode, 0, fresh.stderr)
        graph = json.loads(current)
        link, = graph['jni_candidates']
        self.assertEqual(graph['rust']['functions'][link['rust']]['path'], 'a.rs')
        edge, = json.loads(fresh.stdout)['edges']
        self.assertEqual((edge['source'], edge['target']),
                         ('kotlin:0', f"rust:{link['rust']}"))
        moved.unlink()
        self.commit()
        removed = json.loads(rebuild())
        self.assertFalse(removed['jni_candidates'])
        self.assertEqual([r['name'] for r in removed['jni_unresolved']], [DESTROY])
        self.assertFalse(removed['jni_flow_candidates'])
        self.cli('--verify', artifact, ok=False)

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_slice_cardinality_byte_budget_and_oversized_root(self):
        leaf = 'leaf' + 'x' * 1024
        (self.repo / ('呼出' * 24 + '.kt')).write_text(
            f'fun start() = via()\nfun via() = {leaf}()\nfun {leaf}() = 1\n')
        rev = self.commit()
        args = ['--revision', rev, '--symbol', 'kotlin:0', '--direction', 'out',
                '--hops', '2']
        raw = self.cli(*args)
        complete = json.loads(raw)
        self.assertFalse(complete['slice_truncated'])
        self.assertEqual(len(complete['edges']), 2)
        self.assertEqual(complete['nodes']['kotlin:2']['name'], leaf)
        for flag, value in [('--max-nodes', '2'), ('--max-edges', '1')]:
            with self.subTest(flag=flag):
                limited = json.loads(self.cli(*args, flag, value))
                self.assertTrue(limited['slice_truncated'])
                self.assertEqual(set(limited['nodes']), {'kotlin:0', 'kotlin:1'})
                self.assertEqual([(e['source'], e['target']) for e in limited['edges']],
                                 [('kotlin:0', 'kotlin:1')])
        budget = len(raw) - 100
        self.assertGreaterEqual(budget, 1024)
        bounded = self.cli(*args, '--max-bytes', str(budget))
        self.assertLessEqual(len(bounded), budget)
        sliced = json.loads(bounded)
        self.assertTrue(sliced['slice_truncated'])
        self.assertIn('kotlin:0', sliced['nodes'])
        for edge in sliced['edges']:
            self.assertIn(edge['source'], sliced['nodes'])
            self.assertIn(edge['target'], sliced['nodes'])
        self.cli('--revision', rev, '--symbol', 'kotlin:2', '--hops', '0',
                 '--max-bytes', '1024', ok=False)

    def test_manifest_integrity(self):
        manifest = self.repo / 'input.json'
        data = self.repo / 'kotlin.tsv'
        data.write_bytes(b'bad input')
        manifest.write_text(json.dumps(dict(schema=1, revision=self.rev, producer='fixture',
            profile='debug', inputs={'kotlin.tsv': '0' * 64})))
        self.cli('--evidence', manifest, '--profile', 'release', ok=False)
        self.cli('--evidence', manifest, '--profile', 'debug', ok=False)

    def test_blob_cache_is_identical_and_stale_is_rejected(self):
        full = self.cli()
        self.assertEqual(full, self.cli('--incremental'))
        saved = self.repo / '.git' / 'graph'
        saved.write_bytes(full)
        self.cli('--verify', saved)
        saved.write_bytes(full + b' ')
        self.cli('--verify', saved, ok=False)
        saved.write_bytes(full)
        (self.repo / 'a.rs').write_text('pub fn a() {}\n')
        self.commit()
        self.cli('--verify', saved, ok=False)
        self.cli('--symbol', 'rust:0', '--revision', self.rev, ok=False)
        self.assertEqual(self.cli(), self.cli('--incremental'))
        delta = json.loads(self.cli('--diff', self.rev))
        self.assertEqual(delta['changed_files']['rust'], ['a.rs'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_cross_language_directions_and_bounds(self):
        (self.repo / 'a.rs').write_text(
            '#[unsafe(no_mangle)]\npub extern "system" fn Java_demo_B_f() {}\n')
        (self.repo / 'test.kt').write_text(
            'package demo\nobject B {\n @JvmStatic external fun f()\n}\nfun via() { B.f() }\n')
        rev = self.commit()
        for symbol, direction in [('rust:0', 'in'), ('kotlin:1', 'out')]:
            args = ['--revision', rev, '--symbol', symbol, '--hops', '2', '--direction', direction]
            graph = json.loads(self.cli(*args))
            self.assertEqual(len(graph['edges']), 2)
            self.assertEqual(set(graph['nodes']), {'rust:0', 'kotlin:0', 'kotlin:1'})
            self.assertFalse(graph['nodes']['kotlin:0']['test_candidate'])
            self.assertTrue(graph['nodes']['kotlin:1']['test_candidate'])
            limited = self.cli(*args, '--max-bytes', '1600')
            self.assertLessEqual(len(limited), 1600)
            self.assertTrue(json.loads(limited)['slice_truncated'])
            self.assertTrue(json.loads(self.cli(*args, '--max-nodes', '1'))['slice_truncated'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_literal_registration_callback_and_unknown_dynamic_class(self):
        (self.repo / 'Bridge.kt').write_text("""package demo
object Bridge {
 @JvmStatic external fun choose(x: Int): Int
 @JvmStatic fun receive(x: Int): Int = x
}
""")
        (self.repo / 'a.rs').write_text("""extern "system" fn imp(_: EnvUnowned, _: JClass, x: jint) -> jint { x }
fn bind(env: Env) {
    env.register_native_methods("demo/Bridge", &[NativeMethod {
        name: "choose".into(), sig: "(I)I".into(), fn_ptr: imp as *mut _
    }]);
    env.call_static_method("demo/Bridge", "receive", "(I)I", &[]);
    env.call_static_method(name, "receive", "(I)I", &[]);
    env.call_static_method("demo/Bridge", "receive", "(J)I", &[]);
}
""")
        sha = self.commit()
        graph = json.loads(self.cli())
        self.assertEqual([b['resolution'] for b in graph['rust']['boundaries']],
            ['registration_candidate', 'callback_candidate', 'dynamic_unknown', 'dynamic_unknown'])
        result = json.loads(self.cli('--symbol', 'rust:1', '--revision', sha, '--direction', 'out'))
        self.assertEqual(result['edges'][0]['target'], 'kotlin:1')

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_raw_static_callback_requires_a_matching_kotlin_shape_in_both_directions(self):
        (self.repo / 'Bridge.kt').write_text('''package demo
object Bridge {
 @JvmStatic fun receive(n: Int): Int = n
 @JvmStatic fun receive(n: Long): Long = n
 @JvmStatic fun String.extension(n: Int): Int = n
 @JvmStatic fun inferred() = 1
}
''')
        (self.repo / 'a.rs').write_text(r'''fn send(env: Env) {
    env.call_static_method(r#"demo/Bridge"#, r##"receive"##, r"(I)I", &[JValue::Int(7)]);
}
fn rejected(env: Env) {
    env.call_static_method("demo/Bridge", r"extension", "(I)I", &[JValue::Int(7)]);
    env.call_static_method("demo/Bridge", "inferred", "()V", &[]);
    let name = "receive";
    env.call_static_method("demo/Bridge", name, "(I)I", &[JValue::Int(7)]);
    env.call_static_method("demo/Bridge", "receive", r"(Z)I", &[JValue::Bool(1)]);
    env.call_static_method("demo/Bridge", "recei\x76e", "(I)I", &[JValue::Int(7)]);
}
''')
        rev = self.commit()
        listing = self.repo / '.git' / 'callback.javap'
        listing.write_text('''public final class demo.Bridge {
  public static final int receive(int);
    descriptor: (I)I
  public static final long receive(long);
    descriptor: (J)J
  public static final int extension(java.lang.String, int);
    descriptor: (Ljava/lang/String;I)I
  public static final int inferred();
    descriptor: ()I
}
''')
        for opts in [(), ('--javap', listing)]:
            with self.subTest(listed=bool(opts)):
                graph = json.loads(self.cli(*opts))
                link, = graph['jni_candidates']
                self.assertEqual((link['resolution'], link['descriptor'], link['boundary_path'],
                                  link['boundary_line']), ('callback_candidate', '(I)I', 'a.rs', 2))
                sender = graph['rust']['functions'][link['rust']]
                receiver = graph['kotlin']['functions'][link['kotlin']]
                self.assertEqual(sender['name'], 'send')
                self.assertEqual((receiver['path'], receiver['line'], receiver['name']),
                                 ('Bridge.kt', 3, 'receive'))
                accepted, extension, inferred, dynamic, wrong_sig, escaped = graph['rust']['boundaries']
                self.assertEqual(accepted['resolution'], 'callback_candidate')
                for row in (extension, inferred, dynamic, wrong_sig, escaped):
                    self.assertEqual(row['resolution'], 'dynamic_unknown')
                self.assertEqual(extension['reason'], 'unsupported_callback_receiver')
                self.assertEqual(inferred['reason'], 'callback_return_type_unobserved')
                self.assertEqual(wrong_sig['descriptor'], '(Z)I')
                for row in (dynamic, escaped):
                    self.assertNotIn('owner', row)
                self.assertFalse(graph['jni_flow_candidates'])
                source, target = f"rust:{link['rust']}", f"kotlin:{link['kotlin']}"

                def slice_at(symbol, direction):
                    return json.loads(self.cli(*opts, '--symbol', symbol, '--revision', rev,
                                               '--direction', direction))

                for symbol, direction in [(source, 'out'), (target, 'in')]:
                    edge, = slice_at(symbol, direction)['edges']
                    self.assertEqual((edge['source'], edge['target'], edge['line'],
                                      edge['boundary_path'], edge['descriptor']),
                                     (source, target, 2, 'a.rs', '(I)I'))
                self.assertFalse(slice_at(source, 'in')['edges'])
                self.assertFalse(slice_at(target, 'out')['edges'])
                self.assertFalse(slice_at(f"rust:{extension['caller']}", 'out')['edges'])
                for i, _ in enumerate(graph['kotlin']['functions']):
                    if i != link['kotlin']:
                        self.assertFalse(slice_at(f'kotlin:{i}', 'in')['edges'])

    def test_spaced_jvm_name_after_modifier_spelled_return_type(self):
        spec = importlib.util.spec_from_file_location('deep_jvm', SCRIPTS / 'deep_jvm.py')
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        listing = b'''class demo.Bridge {
  public static final native on receive(int);
    descriptor: (I)Lnative;
}
'''
        method, = module.extract(listing)['methods']
        self.assertEqual(method['name'], 'on receive')
        self.assertNotIn('jni_candidates', method)
        repeated = listing.replace(b'on receive', b'on native receive')
        self.assertEqual(module.extract(repeated)['methods'][0]['name'], 'on native receive')
        adjacent = listing.replace(b'native on receive', b'native native native receive')
        for ambiguous in (adjacent, listing.replace(b'native on', b'native native')):
            method, = module.extract(ambiguous)['methods']
            self.assertIsNone(method['name'])
            self.assertEqual(method['jni_candidates'], [])
            self.assertIn('native native', method['ambiguous_header'])
        generic = '''class demo.Bridge {
  public static <型> 型 receive(型);
    descriptor: (Ljava/lang/Object;)Ljava/lang/Object;
}
'''
        for parameter in ('型', '$T', 'native'):
            data = generic.replace('型', parameter).encode()
            self.assertEqual(module.extract(data)['methods'][0]['name'], 'receive')
        with self.assertRaises(ValueError):
            module.extract(listing.replace(b'native on ', b'').replace(b'Lnative;', b'I'))

        nested = b'''class demo.Bridge {
  public static demo.Outer<java.lang.String>.Inner<java.lang.Integer> ordinary();
    descriptor: ()Ldemo/Outer$Inner;
}
'''
        method, = module.extract(nested)['methods']
        self.assertEqual(method['name'], 'ordinary')

        mixed = nested.replace(b'Outer', b'Outer$Mid')
        self.assertEqual(module.extract(mixed)['methods'][0]['name'], 'ordinary')
        for owner in (b'java.util.Map$Entry', b'java.util.Map.Entry'):
            data = nested.replace(b'demo.Outer<java.lang.String>.Inner<java.lang.Integer>', owner)
            data = data.replace(b'demo/Outer$Inner', b'java/util/Map$Entry')
            self.assertEqual(module.extract(data)['methods'][0]['name'], 'ordinary')
        generic_class = nested.replace(b'Bridge', b'Bridge<T>').replace(
            b'static demo.Outer<java.lang.String>.Inner<java.lang.Integer>', b'T')
        generic_class = generic_class.replace(b'demo/Outer$Inner', b'java/lang/Object')
        self.assertEqual(module.extract(generic_class)['methods'][0]['name'], 'ordinary')
        flagged = listing.replace(b'final native on', b'final native final').replace(
            b'Lnative;', b'Lfinal;')
        self.assertIsNone(module.extract(flagged)['methods'][0]['name'])
        actual = listing.replace(b'final native on', b'native <native> java.lang.String').replace(
            b'Lnative;', b'Ljava/lang/String;')
        method, = module.extract(actual)['methods']
        self.assertEqual(method['name'], 'receive')
        self.assertTrue(method['jni_candidates'])

        bogus = b'''class demo.Bridge {
  public static Bogus receive(int);
    descriptor: (I)Ljava/lang/String;
}
'''
        with self.assertRaises(ValueError):
            module.extract(bogus)
        with self.assertRaises(ValueError):
            module.extract(bogus.replace(b'Bogus', b'Bogus<Bogus>'))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_callback_internal_and_spaced_jvm_names_with_and_without_listing(self):
        (self.repo / 'Bridge.kt').write_text('''package demo
object Bridge {
 @JvmStatic internal fun receive(n: Int): Int = n
 @JvmStatic @JvmName("receive") fun other(n: Int): Int = n
 @JvmStatic fun `on receive`(n: Int): Int = n
 @JvmStatic fun publicReceive(n: Int): Int = n
}
''')
        (self.repo / 'a.rs').write_text('''fn send(env: Env) {
    env.call_static_method("demo/Bridge", "receive", "(I)I", &[JValue::Int(7)]);
    env.call_static_method("demo/Bridge", "on receive", "(I)I", &[JValue::Int(7)]);
    env.call_static_method("demo/Bridge", "publicReceive", "(I)I", &[JValue::Int(7)]);
}
''')
        rev = self.commit()
        listing = self.repo / '.git' / 'internal-callback.javap'
        listing.write_text('''class demo.Bridge {
  public static final int receive$main(int);
    descriptor: (I)I
  public static final int receive(int);
    descriptor: (I)I
  public static final int on receive(int);
    descriptor: (I)I
  public static final int publicReceive(int);
    descriptor: (I)I
}
''')
        spaced = listing.with_name('spaced.javap')
        spaced.write_text(listing.read_text().replace('int publicReceive(', 'int on publicReceive('))
        for opts in [(), ('--javap', listing), ('--javap', spaced)]:
            with self.subTest(opts=opts):
                graph = json.loads(self.cli(*opts))
                rust, kotlin = graph['rust']['functions'], graph['kotlin']['functions']

                targets = {fn['name'].strip('`'): f'kotlin:{i}' for i, fn in enumerate(kotlin)}
                source = next(f'rust:{i}' for i, fn in enumerate(rust) if fn['name'] == 'send')
                expected = {targets['on receive'], targets['publicReceive']}
                if spaced in opts:
                    expected.remove(targets['publicReceive'])
                self.assertEqual(len(graph['jni_candidates']), len(expected))
                self.assertEqual(graph['rust']['boundaries'][0]['reason'],
                                 'unsupported_callback_internal_jvm_name')

                def edges(symbol, direction):
                    result = json.loads(self.cli(*opts, '--revision', rev, '--symbol', symbol,
                                                 '--direction', direction))
                    return {(e['source'], e['target']) for e in result['edges']}

                self.assertEqual(edges(source, 'out'), {(source, t) for t in expected})
                for target in targets.values():
                    self.assertEqual(edges(target, 'in'),
                                     {(source, target)} if target in expected else set())

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_callback_jvm_shape_guards_and_extension_overload(self):
        (self.repo / 'Bridge.kt').write_text('''package demo
object Bridge {
 @JvmStatic fun variadic(vararg n: Int): Int = n.size
 @JvmStatic fun nullableUnit(): Unit? = null
 @JvmStatic @kotlin.jvm.JvmName("renamed") fun replaced(n: Int): Int = n
 @JvmStatic @kotlin.jvm.JvmName("replaced") fun replacement(n: Int): Int = n
 @JvmStatic fun receive(n: Int): Int = n
 @JvmStatic fun String.receive(n: Int): Int = n
 @JvmStatic fun uncertain(n: Int): Int = n
 @JvmStatic fun uncertain(vararg n: Int): Int = n.size
 @JvmStatic @kotlin.jvm.`JvmName`("formerlyQuoted") fun quoted(n: Int): Int = n
 @JvmStatic @JvmName("quoted") fun otherSource(n: Int): Int = n
}
''')
        calls = [
            ('wrong_vararg', 'variadic', '(I)I'),
            ('unsupported_array', 'variadic', '([I)I'),
            ('wrong_unit', 'nullableUnit', '()V'),
            ('boxed_unit', 'nullableUnit', '()Lkotlin/Unit;'),
            ('renamed_source', 'replaced', '(I)I'),
            ('ordinary', 'receive', '(I)I'),
            ('unsupported_extension', 'receive', '(Ljava/lang/String;I)I'),
            ('ambiguous', 'uncertain', '(I)I'),
            ('quoted_rename', 'quoted', '(I)I'),
        ]
        (self.repo / 'a.rs').write_text(''.join(
            f'fn {caller}(env: Env) {{\n'
            f'    env.call_static_method("demo/Bridge", "{name}", "{desc}", &[]);\n}}\n'
            for caller, name, desc in calls))
        rev = self.commit()
        listing = self.repo / '.git' / 'callback-shapes.javap'
        listing.write_text('''class demo.Bridge {
  public static int variadic(int...);
    descriptor: ([I)I
  public static kotlin.Unit nullableUnit();
    descriptor: ()Lkotlin/Unit;
  public static int renamed(int);
    descriptor: (I)I
  public static int replaced(int);
    descriptor: (I)I
  public static int receive(int);
    descriptor: (I)I
  public static int receive(java.lang.String, int);
    descriptor: (Ljava/lang/String;I)I
  public static int uncertain(int);
    descriptor: (I)I
  public static int uncertain(int...);
    descriptor: ([I)I
  public static int formerlyQuoted(int);
    descriptor: (I)I
  public static int quoted(int);
    descriptor: (I)I
}
''')
        for opts in [(), ('--javap', listing)]:
            with self.subTest(listed=bool(opts)):
                graph = json.loads(self.cli(*opts))
                rust, kotlin = (graph[lang]['functions'] for lang in ('rust', 'kotlin'))
                self.assertEqual([(rust[r['rust']]['name'], kotlin[r['kotlin']]['line'],
                                   r['descriptor'], r['boundary_line'])
                                  for r in graph['jni_candidates']],
                                 [('boxed_unit', 4, '()Lkotlin/Unit;', 11),
                                  ('ordinary', 7, '(I)I', 17)])
                rows = {rust[b['caller']]['name']: b for b in graph['rust']['boundaries']}
                self.assertEqual(rows['wrong_vararg']['reason'], 'unsupported_callback_vararg')
                self.assertEqual(rows['renamed_source']['reason'], 'unsupported_callback_jvm_name')
                for name, reason in [('quoted_rename', 'unsupported_callback_jvm_name'),
                                     ('ambiguous', 'ambiguous_callback_shape')]:
                    self.assertEqual(rows[name]['resolution'], 'dynamic_unknown')
                    self.assertEqual(rows[name]['reason'], reason)
                self.assertFalse(graph['jni_flow_candidates'])
                for lang, direction in [('rust', 'out'), ('kotlin', 'in')]:
                    for index, fn in enumerate(graph[lang]['functions']):
                        symbol = f'{lang}:{index}'
                        with self.subTest(symbol=symbol, name=fn['name']):
                            sliced = json.loads(self.cli(*opts, '--revision', rev,
                                                         '--symbol', symbol, '--direction', direction))
                            expected = [
                                (f"rust:{link['rust']}", f"kotlin:{link['kotlin']}",
                                 'a.rs', link['boundary_line'], link['descriptor'])
                                for link in graph['jni_candidates'] if link[lang] == index]
                            self.assertEqual([(e['source'], e['target'], e['boundary_path'],
                                               e['line'], e['descriptor']) for e in sliced['edges']],
                                             expected)

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_callback_declaration_does_not_compete_with_native_registration(self):
        (self.repo / 'Bridge.kt').write_text('''package demo
object Bridge {
 @JvmStatic external fun choose(x: Int): Int
 @JvmStatic @JvmName("other") fun String.choose(x: Int): Int = x
}
''')
        (self.repo / 'a.rs').write_text('''extern "system" fn imp(_: EnvUnowned, _: JClass, x: jint) -> jint { x }
fn bind(env: Env) {
    env.register_native_methods("demo/Bridge", &[NativeMethod {
        name: "choose".into(), sig: "(I)I".into(), fn_ptr: imp as *mut _
    }]);
}
''')
        rev = self.commit()
        listing = self.repo / '.git' / 'registration.javap'
        listing.write_text('''class demo.Bridge {
  public static native int choose(int);
    descriptor: (I)I
  public static int other(java.lang.String, int);
    descriptor: (Ljava/lang/String;I)I
}
''')
        for opts in [(), ('--javap', listing)]:
            with self.subTest(listed=bool(opts)):
                graph = json.loads(self.cli(*opts))
                link, = graph['jni_candidates']
                self.assertEqual(link['resolution'], 'registration_candidate')
                self.assertEqual(graph['kotlin']['functions'][link['kotlin']]['line'], 3)
                self.assertEqual(graph['rust']['functions'][link['rust']]['name'], 'imp')
                self.assertFalse(graph['jni_unresolved'])
                source, target = f"kotlin:{link['kotlin']}", f"rust:{link['rust']}"
                for symbol, direction in [(source, 'out'), (target, 'in')]:
                    sliced = json.loads(self.cli(*opts, '--revision', rev, '--symbol', symbol,
                                                 '--direction', direction))
                    edge, = sliced['edges']
                    self.assertEqual((edge['source'], edge['target'], edge['resolution'],
                                      edge['boundary_path'], edge['boundary_line'], edge['descriptor']),
                                     (source, target, 'registration_candidate', 'a.rs', 3, '(I)I'))

    def status_fixture(self, rust, declaration='@JvmStatic external fun nativeDestroy(handle: Long): Int'):
        bridge = self.repo / 'native/android/src/bridge.rs'
        bridge.parent.mkdir(parents=True, exist_ok=True)
        bridge.write_text(rust)
        (self.repo / 'NativeBridge.kt').write_text(
            'package io.github.tinmachine.eidolon\nobject NativeBridge {\n ' + declaration + '\n}\n')
        return self.commit()

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_syntax_diff_reports_parser_status_and_incremental_results(self):
        sys.path.insert(0, str(SCRIPTS))
        try:
            from deep_native_baseline import changed
        finally:
            sys.path.pop(0)
        base = self.status_fixture(STATUS_DIRECT)
        before = {parser: json.loads(self.cli(without=parser))
                  for parser in (None, 'tree_sitter_rust')}
        (self.repo / 'native/android/src/bridge.rs').unlink()
        after = self.commit()
        for without in (None, 'tree_sitter_rust'):
            with self.subTest(without=without):
                raw = self.cli('--diff', base, without=without)
                self.assertEqual(raw, self.cli('--diff', base, '--incremental', without=without))
                result = json.loads(raw)
                current = json.loads(self.cli(without=without))
                self.assertEqual(result['parser_status'],
                                 changed(before[without], current)['parser_status'])
                self.assertNotIn('parser_status', changed(before[without], current, syntax=False))
                self.assertEqual(result['base'], base)
                self.assertEqual(result['revision'], after)
                self.assertEqual(result['changed_files']['rust'], ['native/android/src/bridge.rs'])
                self.assertFalse(result['added_jni'])
                removed = [['NativeBridge.kt', 'native/android/src/bridge.rs', DESTROY]]
                self.assertEqual(result['removed_jni'], [] if without else removed)
                for side in ('before', 'after'):
                    status = result['parser_status'][side]
                    self.assertEqual(status['kotlin']['status'], 'syntax')
                    self.assertEqual(status['kotlin']['parsed_without_errors'], 1)
                    if without:
                        self.assertEqual(status['rust']['status'], 'unavailable')
                        self.assertEqual(status['rust']['error'], 'ModuleNotFoundError')
                    else:
                        self.assertEqual(status['rust']['status'], 'syntax')
                        self.assertNotIn('error', status['rust'])

        unchanged = self.cli('--diff', after)
        self.assertEqual(unchanged, self.cli('--diff', after, '--incremental'))
        unchanged_delta = json.loads(unchanged)
        self.assertFalse(unchanged_delta['added_jni'])
        self.assertFalse(unchanged_delta['removed_jni'])
        for side in ('before', 'after'):
            self.assertEqual(unchanged_delta['parser_status'][side]['rust']['status'], 'syntax')
            self.assertEqual(unchanged_delta['parser_status'][side]['kotlin']['status'], 'syntax')

        (self.repo / 'invalid.rs').write_text('fn broken( {')
        self.commit()
        raw = self.cli('--diff', after)
        self.assertEqual(raw, self.cli('--diff', after, '--incremental'))
        status = json.loads(raw)['parser_status']
        self.assertEqual(status['before']['rust']['status'], 'syntax')
        self.assertEqual(status['after']['rust']['status'], 'partial')
        self.assertTrue(status['after']['rust']['first_error_per_file'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_status_entry_and_direct_export_evidence(self):
        create = ('#[unsafe(no_mangle)]\npub extern "system" fn ' + BRIDGE_PREFIX
                  + "nativeCreate<'a>(_: EnvUnowned<'a>, _: JClass<'a>, _: JString<'a>) -> jlong { 1 }\n")
        stop = 'status_entry!(' + BRIDGE_PREFIX + 'nativeRequestStop, request_stop);\n'
        rust = create + STATUS_RULE + stop + STATUS_CALL
        rev = self.status_fixture(rust, '@JvmStatic external fun nativeCreate(config: String): Long\n'
                                  ' @JvmStatic external fun nativeRequestStop(handle: Long): Int\n'
                                  ' @JvmStatic external fun nativeDestroy(handle: Long): Int')
        listing = self.repo / '.git' / 'bridge.javap'
        listing.write_text('class io.github.tinmachine.eidolon.NativeBridge {\n'
                           '  public static native long nativeCreate(java.lang.String);\n'
                           '    descriptor: (Ljava/lang/String;)J\n'
                           '  public static native int nativeRequestStop(long);\n'
                           '    descriptor: (J)I\n'
                           '  public static native int nativeDestroy(long);\n'
                           '    descriptor: (J)I\n}\n')
        source = json.loads(self.cli())
        self.assertEqual(len(source['jni_candidates']), 3)
        self.assertFalse(source['jni_unresolved'])
        graph = json.loads(self.cli('--javap', listing))
        self.assertEqual(len(graph['jni_candidates']), 3)
        links = {graph['kotlin']['functions'][r['kotlin']]['name']: r
                 for r in graph['jni_candidates']}
        self.assertEqual(set(links), {'nativeCreate', 'nativeRequestStop', 'nativeDestroy'})
        functions = graph['rust']['functions']
        self.assertNotIn('macro', functions[links['nativeCreate']['rust']])
        self.assertEqual(functions[links['nativeRequestStop']['rust']]['macro_method'], 'request_stop')
        link = links['nativeDestroy']
        item = functions[link['rust']]
        self.assertEqual(item['name'], DESTROY)
        self.assertEqual(item['macro'], 'status_entry')
        self.assertEqual(item['macro_method'], 'destroy')
        self.assertEqual(item['macro_definition_line'], create.count('\n') + 1)
        self.assertEqual(rust.splitlines()[item['line'] - 1].strip(), DESTROY + ',')
        self.assertEqual(item['column'], 4)
        self.assertEqual(item['path'], 'native/android/src/bridge.rs')
        self.assertEqual(link['resolution'], 'short_name_candidate')
        self.assertEqual(link['rust_shape'], 'compatible_shape')
        self.assertEqual(link['arguments'], [[0, 2]])
        self.assertTrue(link['return_candidate'])
        self.assertFalse(graph['jni_handle_flow']['candidates'])
        for lang, direction in [('kotlin', 'out'), ('rust', 'in')]:
            result = json.loads(self.cli('--symbol', f'{lang}:{link[lang]}', '--revision', rev,
                                         '--direction', direction, '--javap', listing))
            self.assertEqual([(e['source'], e['target']) for e in result['edges']],
                             [(f"kotlin:{link['kotlin']}", f"rust:{link['rust']}")])
        self.assertEqual(self.cli('--incremental'), self.cli())
        self.assertEqual(self.cli('--incremental'), self.cli())

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_status_entry_rejects_unsupported_and_competing_exports(self):
        good = STATUS_RULE + STATUS_CALL
        cases = {
            'missing definition': STATUS_CALL,
            'definition after invocation': STATUS_CALL + STATUS_RULE,
            'duplicate definition': STATUS_RULE + good,
            'commented shadow definition': (
                STATUS_RULE + 'macro_rules! /* shadow */ status_entry { '
                '($n:ident, $m:ident) => {}; }\n' + STATUS_CALL),
            'different expansion': good.replace('global().$method(handle)', 'global().other(handle)'),
            'different ABI': good.replace('"system"', '"C"'),
            'wrong forwarded type': good.replace('handle: jlong', 'handle: jint'),
            'different method': good.replace('    destroy\n', '    request_stop\n'),
            'extra argument': good.replace('    destroy\n', '    destroy, other\n'),
            'qualified invocation': STATUS_RULE + 'other::' + STATUS_CALL,
            'nested invocation': STATUS_RULE + 'fn f() {\n' + STATUS_CALL + '}\n',
            'conditional invocation': STATUS_RULE + '#[cfg(feature = "other")]\n' + STATUS_CALL,
            'comment': STATUS_RULE + '// status_entry!(' + DESTROY + ', destroy);\n',
            'duplicate invocation': good + STATUS_CALL,
            'macro and direct': good + STATUS_DIRECT,
            'non-exported duplicate': good + 'fn ' + DESTROY + '() {}\n',
            'short and long': good + STATUS_DIRECT.replace(DESTROY, DESTROY + '__J'),
            'export alias': good + '#[unsafe(export_name = "' + DESTROY + '")]\nfn other() {}\n',
            'raw export alias': good + '#[unsafe(export_name = r"' + DESTROY + '")]\nfn other() {}\n',
            'hashed raw export alias': (
                good + '#[unsafe(export_name = r##"' + DESTROY + '"##)]\nfn other() {}\n'),
            'wrong direct ABI': STATUS_DIRECT.replace('handle: jlong', 'handle: jint'),
        }
        for label, rust in cases.items():
            with self.subTest(label=label):
                self.status_fixture(rust)
                graph = json.loads(self.cli())
                self.assertFalse(graph['jni_candidates'])
                self.assertEqual([r['name'] for r in graph['jni_unresolved']], [DESTROY])
                self.assertFalse(graph['jni_flow_candidates'])
        self.status_fixture(STATUS_DIRECT)
        direct = json.loads(self.cli())
        self.assertEqual(len(direct['jni_candidates']), 1)
        self.assertNotIn('macro', direct['rust']['functions'][direct['jni_candidates'][0]['rust']])
        (self.repo / 'other.rs').write_text('fn ' + DESTROY + '() {}\n')
        self.commit()
        self.assertFalse(json.loads(self.cli())['jni_candidates'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_listed_direct_export_distinguishes_only_plain_namesakes(self):
        listing = self.repo / '.git' / 'bridge.javap'
        listing.write_text('class io.github.tinmachine.eidolon.NativeBridge {\n'
                           '  public static native int nativeDestroy(long);\n'
                           '    descriptor: (J)I\n}\n')
        plain = 'fn ' + DESTROY + '() {}\n'
        for label, wrapper, other, accepted in [
                ('plain namesake', STATUS_DIRECT, plain, True),
                ('attributed unknown ABI', STATUS_DIRECT, '#[unsafe(no_mangle)]\n' + plain, False),
                ('two direct exports', STATUS_DIRECT, STATUS_DIRECT, False),
                ('macro and plain namesake', STATUS_RULE + STATUS_CALL, plain, False),
                ('plain and long export', STATUS_DIRECT,
                 plain + STATUS_DIRECT.replace(DESTROY, DESTROY + '__J'), False),
                ('plain and alias', STATUS_DIRECT,
                 plain + '#[unsafe(export_name = "' + DESTROY + '")]\nfn alias() {}\n', False)]:
            with self.subTest(label=label):
                (self.repo / 'other.rs').write_text(other)
                self.status_fixture(wrapper)
                self.assertFalse(json.loads(self.cli())['jni_candidates'])
                graph = json.loads(self.cli('--javap', listing))
                links = graph['jni_candidates']
                self.assertEqual(len(links), int(accepted))
                self.assertEqual(bool(graph['jni_unresolved']), not accepted)
                self.assertFalse(graph['jni_handle_flow']['candidates'])
                if accepted:
                    link = links[0]
                    target = graph['rust']['functions'][link['rust']]
                    self.assertEqual(target['path'], 'native/android/src/bridge.rs')
                    self.assertEqual(target['name'], DESTROY)
                    self.assertNotIn('macro', target)
                    self.assertEqual(link['resolution'], 'short_name_candidate')
                    self.assertEqual(link['rust_shape'], 'compatible_shape')
                    self.assertTrue(link['javap_static'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_status_entry_requires_unique_static_kotlin_shape(self):
        decl = '@JvmStatic external fun nativeDestroy(handle: Long): Int'
        for declaration in (decl.replace('Long', 'Int'), decl.replace('Int', 'Long'),
                            decl.replace('@JvmStatic ', ''), decl + '\n ' + decl,
                            decl + '\n ' + decl.replace('Long', 'Int')):
            with self.subTest(declaration=declaration):
                self.status_fixture(STATUS_RULE + STATUS_CALL, declaration)
                graph = json.loads(self.cli())
                self.assertFalse(graph['jni_candidates'])
                self.assertTrue(graph['jni_unresolved'])
        self.status_fixture(STATUS_RULE + STATUS_CALL)
        listing = self.repo / '.git' / 'bridge.javap'
        for modifiers, descriptor in [('native', '(J)I'), ('static native', '(I)I')]:
            with self.subTest(modifiers=modifiers, descriptor=descriptor):
                listing.write_text('class io.github.tinmachine.eidolon.NativeBridge {\n'
                                   f'  public {modifiers} int nativeDestroy(long);\n'
                                   f'    descriptor: {descriptor}\n}}\n')
                graph = json.loads(self.cli('--javap', listing))
                self.assertFalse(graph['jni_candidates'])
                self.assertTrue(graph['jni_unresolved'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_nonstatic_direct_name_is_not_a_traversable_binding(self):
        rev = self.status_fixture(STATUS_DIRECT)
        listing = self.repo / '.git' / 'bridge.javap'
        listing.write_text('class io.github.tinmachine.eidolon.NativeBridge {\n'
                           '  public native int nativeDestroy(long);\n'
                           '    descriptor: (J)I\n}\n')
        graph = json.loads(self.cli('--javap', listing))
        self.assertEqual(len(graph['jni_candidates']), 1)
        link = graph['jni_candidates'][0]
        self.assertEqual(link['resolution'], 'short_name_candidate')
        self.assertIs(link['javap_static'], False)
        self.assertTrue(link['name_only'])
        self.assertEqual(link['reason'], 'jvm_static_mismatch')
        self.assertTrue({'rust_shape', 'arguments', 'return_candidate'}.isdisjoint(link))
        self.assertFalse(graph['jni_flow_candidates'])
        self.assertFalse(graph['jni_handle_flow']['candidates'])
        for lang, direction in [('kotlin', 'out'), ('rust', 'in')]:
            with self.subTest(lang=lang, direction=direction):
                symbol = f'{lang}:{link[lang]}'
                result = json.loads(self.cli('--symbol', symbol, '--revision', rev,
                                             '--direction', direction, '--javap', listing))
                self.assertFalse(result['edges'])
                self.assertEqual(list(result['nodes']), [symbol])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_registration_conflicts_aliases_and_callback_direction(self):
        implementation = 'extern "system" fn imp(_: EnvUnowned, _: JClass, x: jlong) -> jint { 0 }\n'
        registration = ('env.register_native_methods("' + BRIDGE_OWNER + '", &[NativeMethod {\n'
                        '    name: "nativeDestroy".into(), sig: "(J)I".into(), fn_ptr: imp as *mut _\n'
                        '}]);\n')
        callback = 'env.call_static_method("' + BRIDGE_OWNER + '", "nativeDestroy", "(J)I", &[]);\n'
        shorthand = 'let fn_ptr = opaque();\n' + registration.replace('fn_ptr: imp as *mut _', 'fn_ptr')
        for label, prefix, body in [
                ('static and registration', STATUS_RULE + STATUS_CALL, registration),
                ('static and shorthand registration', STATUS_RULE + STATUS_CALL, shorthand),
                ('explicit and shorthand registrations', '', registration + shorthand),
                ('two registrations', '', registration + registration),
                ('pointer alias', '', 'let alias = imp;\n' + registration.replace('imp as', 'alias as')),
                ('shadowed pointer', '', 'let imp = other;\n' + registration),
                ('if let binding', '', 'if let Some(r#imp) = load() {\n' + registration + '}\n'),
                ('match arm binding', '', 'match load() { Some(r#imp) => {\n'
                 + registration + '}, _ => {} }\n'),
                ('block import alias', '', registration + 'use other::function as r#imp;\n'),
                ('different registration type', '',
                 registration.replace('NativeMethod {', 'other::jni::NativeMethod {')),
                ('qualified pointer', '', registration.replace('imp as', 'other::imp as')),
                ('other module', 'mod other { ' + implementation + '}\n', registration),
                ('callback to native', '', callback),
                ('dynamic class', '', registration.replace('"' + BRIDGE_OWNER + '"', 'class_name'))]:
            with self.subTest(label=label):
                self.status_fixture(prefix + implementation + 'fn bind(env: Env) {\n' + body + '}\n')
                graph = json.loads(self.cli())
                self.assertTrue(graph['rust']['boundaries'])
                self.assertTrue(all(r['resolution'] == 'dynamic_unknown'
                                    for r in graph['rust']['boundaries']))
                self.assertFalse(graph['jni_candidates'])
                self.assertTrue(graph['jni_unresolved'])
                self.assertFalse(graph['jni_flow_candidates'])
                if shorthand in body:
                    boundary = graph['rust']['boundaries'][-1]
                    self.assertEqual((boundary['owner'], boundary['name'], boundary['descriptor']),
                                     (BRIDGE_OWNER, 'nativeDestroy', '(J)I'))
                    self.assertIsNone(boundary['implementation'])
                    self.assertEqual(graph['jni_unresolved'][0]['reason'],
                                     'ambiguous_jni_registration')
        self.status_fixture(implementation + 'fn bind(env: Env) {\n' + registration + '}\n')
        graph = json.loads(self.cli())
        self.assertEqual([r['resolution'] for r in graph['jni_candidates']], ['registration_candidate'])
        self.assertFalse(graph['jni_unresolved'])
        self.assertFalse(graph['jni_flow_candidates'])
        self.status_fixture('fn bind(env: Env) {\n' + callback + '}\n',
                            '@JvmStatic fun nativeDestroy(handle: Long): Int = 0')
        listing = self.repo / '.git' / 'bridge.javap'
        for modifier, expected in [('static ', ['callback_candidate']), ('', [])]:
            listing.write_text('class io.github.tinmachine.eidolon.NativeBridge {\n'
                               f'  public {modifier}int nativeDestroy(long);\n'
                               '    descriptor: (J)I\n}\n')
            graph = json.loads(self.cli('--javap', listing))
            self.assertEqual([r['resolution'] for r in graph['jni_candidates']], expected)
            self.assertFalse(graph['jni_flow_candidates'])
        # Without javap, only the ordinary source-level static shape is supported.
        ordinary = json.loads(self.cli())
        self.assertEqual([r['resolution'] for r in ordinary['jni_candidates']],
                         ['callback_candidate'])
        self.status_fixture('fn bind(env: Env) {\n' + callback + '}\n',
                            '@JvmStatic suspend fun nativeDestroy(handle: Long): Int = 0')
        suspended = json.loads(self.cli())
        self.assertTrue(suspended['kotlin']['functions'][0]['suspend'])
        self.assertEqual([r['resolution'] for r in suspended['rust']['boundaries']],
                         ['dynamic_unknown'])
        self.assertFalse(suspended['jni_candidates'])
        self.assertFalse(suspended['jni_flow_candidates'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_competing_jni_spellings_veto_paths_and_argument_transfers(self):
        decl = '@JvmStatic external fun nativeDestroy(handle: Long): Int'
        quoted = decl.replace('nativeDestroy', '`nativeDestroy`')
        suspended = decl.replace('external fun', 'external suspend fun')
        macro = STATUS_RULE + STATUS_CALL
        implementation = 'extern "system" fn imp(_: EnvUnowned, _: JClass, x: jlong) -> jint { 0 }\n'
        registration = ('env.register_native_methods("' + BRIDGE_OWNER + '", &[NativeMethod {\n'
                        '    name: "nativeDestroy".into(), sig: "(J)I".into(), fn_ptr: imp as *mut _\n'
                        '}]);\n')
        spaced = registration.replace('"nativeDestroy".into()', '"nativeDestroy" .into()')
        commented = spaced.replace('&[NativeMethod', '/* methods */ &[NativeMethod')
        multiline = spaced.replace('"(J)I".into()', '"(J)I" /* sig */\n . into ( )')
        qualified = registration.replace('NativeMethod {', 'jni :: NativeMethod {')
        commented_type = registration.replace('NativeMethod {', 'jni:: /* methods */ NativeMethod {')
        raw_name = spaced.replace('"nativeDestroy"', 'r#"nativeDestroy"#')
        raw_sig = registration.replace('"(J)I"', 'r"(J)I"')
        raw_owner = registration.replace('"' + BRIDGE_OWNER + '"', 'r##"' + BRIDGE_OWNER + '"##')
        raw_fields = [(f'raw field {key}', registration.replace(f'{key}:', f'r#{key}:'))
                      for key in ('name', 'sig', 'fn_ptr')]

        def bind(body):
            return implementation + 'fn bind(env: Env) {\n' + body + '}\n'

        listing = (b'class io.github.tinmachine.eidolon.NativeBridge {\n'
                   b'  public static native int nativeDestroy(long);\n'
                   b'    descriptor: (J)I\n}\n')
        blocked = 'ambiguous_or_unsupported_rust_export'
        conflict = 'ambiguous_jni_registration'
        cases = [
            ('unique macro', macro, decl, None),
            ('unique direct', STATUS_DIRECT, decl, None),
            ('long macro', macro + STATUS_CALL.replace(DESTROY, DESTROY + '__J'), decl, blocked),
            ('raw export', macro + STATUS_DIRECT.replace(DESTROY, 'r#' + DESTROY), decl, blocked),
            ('raw shadow', bind('let r#imp = other;\n' + registration), decl,
             'unresolved_registration_pointer'),
            ('shorthand shadow', bind('let P { r#imp } = load();\n' + registration), decl,
             'unresolved_registration_pointer'),
            ('outer block shadow', bind('let r#imp = other;\n{\n' + registration + '}\n'), decl,
             'unresolved_registration_pointer'),
            ('nested initializer shadow', bind('let result = { let r#imp = other;\n'
                                               + registration + '};\n'), decl,
             'unresolved_registration_pointer'),
            ('parameter shadow', bind(registration).replace('env: Env', 'env: Env, r#imp: Ptr'),
             decl, 'unresolved_registration_pointer'),
            ('const parameter shadow', bind(registration).replace(
                'fn bind(', 'fn bind<const r#imp: usize>('), decl,
             'unresolved_registration_pointer'),
            ('active loop binding', bind('for r#imp in items {\n' + registration + '}\n'),
             decl, 'unresolved_registration_pointer'),
            ('spaced registration', macro + bind(spaced), decl, conflict),
            ('spaced registration type', macro + bind(qualified), decl, conflict),
            ('commented registration type', macro + bind(commented_type), decl, conflict),
            ('commented type with opaque pointer', macro + bind(
                commented_type.replace('imp as', 'other::imp as')), decl, conflict),
            ('raw registration name', macro + bind(raw_name), decl, conflict),
            ('raw name with opaque pointer', macro + bind(
                raw_name.replace('imp as', 'other::imp as')), decl, conflict),
            ('raw registration descriptor', macro + bind(raw_sig), decl, conflict),
            ('raw descriptor with opaque pointer', macro + bind(
                raw_sig.replace('imp as', 'other::imp as')), decl, conflict),
            ('raw registration owner', macro + bind(raw_owner), decl, conflict),
            ('commented argument list', macro + bind(commented), decl, conflict),
            ('commented argument list with opaque pointer', macro + bind(
                commented.replace('imp as', 'other::imp as')), decl, conflict),
            ('opaque pointer with known key', STATUS_DIRECT + bind(
                multiline.replace('imp as', 'other::imp as')), decl, conflict),
            ('commented alias', macro + '#[unsafe(export_name = /* alias */ "' + DESTROY
             + '")]\nfn alias() {}\n', decl, blocked),
            ('commented raw alias', macro + '#[unsafe(export_name = /* alias */ r##"' + DESTROY
             + '"##)]\nfn alias() {}\n', decl, blocked),
            ('quoted registration conflict', macro + bind(registration), quoted, conflict),
            ('suspend macro', macro, suspended, 'unsupported_suspend_jni'),
            ('suspend direct', STATUS_DIRECT, suspended, 'unsupported_suspend_jni'),
        ]
        for label, body in raw_fields:
            cases.append((label, macro + bind(body), decl, conflict))
        for name in (DESTROY, DESTROY + '__J'):
            for invocation in (f'status_entry![{name}, destroy];',
                               f'status_entry!{{{name}, destroy}}'):
                cases.append((invocation, macro + invocation + '\n', decl, blocked))
        for label, rust, declaration, reason in cases:
            with self.subTest(label=label):
                is_suspend = declaration == suspended
                use = ('package io.github.tinmachine.eidolon\n'
                       + ('suspend ' if is_suspend else '')
                       + 'fun use() = NativeBridge.nativeDestroy(1L)\n')
                (self.repo / 'Use.kt').write_text(use)
                rev = self.status_fixture(rust, declaration)
                bridge = (self.repo / 'NativeBridge.kt').read_text()
                arg = use.index('1L')
                ir = (k2_row('file', 'Use.kt') + k2_row('file', 'NativeBridge.kt')
                      + k2_row('call', 'Use.kt', use.index('nativeDestroy'), use.rindex(')') + 1,
                               'NativeBridge.kt', bridge.index('fun '), 'nativeDestroy',
                               'kotlin.Int', str(is_suspend).lower(),
                               f"{use.index('NativeBridge')},{arg}"))
                inputs = {'kotlin.tsv': ir, 'bridge.javap': listing}
                source = json.loads(self.cli())
                graph = self.compiler_fixture(rev, 'jni-conflicts', inputs)
                for result in (source, graph):
                    self.assertEqual([(r['name'], r['reason']) for r in result['jni_unresolved']],
                                     [(DESTROY, reason)] if reason else [])
                    self.assertEqual(len(result['jni_candidates']), int(reason is None))
                if declaration == decl:
                    self.assertEqual(graph['kotlin']['calls'][0]['resolution'], 'k2_ir_reference')
                if reason is None:
                    transfer, = graph['jni_flow_candidates']
                    self.assertEqual(transfer['argument_to_rust'], [[arg, 2]])
                    self.assertEqual(transfer['rust'], graph['jni_candidates'][0]['rust'])
                    continue
                self.assertFalse(graph['jni_flow_candidates'])
                self.assertFalse(graph['jni_handle_flow']['candidates'])
                self.assertFalse(source['jni_flow_candidates'])
                shadowed = reason == 'unresolved_registration_pointer'
                if shadowed:
                    for result in (source, graph):
                        boundary, = result['rust']['boundaries']
                        self.assertIsNone(boundary['implementation'])
                        self.assertEqual(boundary['resolution'], 'dynamic_unknown')
                if reason == conflict:
                    boundary, = graph['rust']['boundaries']
                    self.assertEqual((boundary['owner'], boundary['name'], boundary['descriptor']),
                                     (BRIDGE_OWNER, 'nativeDestroy', '(J)I'))
                    self.assertEqual(boundary['resolution'], 'dynamic_unknown')
                    self.assertEqual(boundary['implementation'],
                                     None if 'other::imp' in rust else 'imp')
                target = 'imp' if shadowed else DESTROY
                index = next(i for i, fn in enumerate(graph['rust']['functions'])
                             if fn['name'] == target)
                kotlin = graph['jni_unresolved'][0]['kotlin']
                for symbol, direction in [(f'kotlin:{kotlin}', 'out'), (f'rust:{index}', 'in')]:
                    opts = ('--revision', rev, '--symbol', symbol, '--direction', direction)
                    for sliced in (json.loads(self.cli(*opts)),
                                   self.compiler_fixture(rev, 'jni-conflicts', inputs, *opts)):
                        self.assertFalse(sliced['edges'])
                        self.assertEqual(list(sliced['nodes']), [symbol])

        # A let is not visible before its declaration, in its own initializer,
        # or beyond the block that introduces it.
        for label, body in [
                ('later let', registration + 'let r#imp = other;\n'),
                ('finished sibling block', '{ let r#imp = other; }\n' + registration),
                ('own initializer', 'let r#imp = ' + registration),
                ('ordinary function reference', 'observe(imp);\n' + registration),
                ('initializer reference', 'let saved = r#imp;\n' + registration),
                ('finished loop binding', 'for r#imp in items {}\n' + registration),
                ('loop iterator reference', 'for item in [imp] {\n' + registration + '}\n'),
                ('finished conditional binding', 'if let Some(r#imp) = load() {}\n' + registration),
                ('other match arm binding', 'match load() { Some(r#imp) => {}, _ => {\n'
                 + registration + '} }\n'),
                ('commented registration', commented),
                ('spaced registration type', qualified),
                ('commented registration type', commented_type),
                ('raw registration name', raw_name),
                ('raw registration descriptor', raw_sig),
                ('raw registration owner', raw_owner),
                *raw_fields]:
            with self.subTest(label=label):
                self.status_fixture(bind(body))
                graph = json.loads(self.cli())
                boundary, = graph['rust']['boundaries']
                self.assertEqual((boundary['implementation'], boundary['resolution']),
                                 ('imp', 'registration_candidate'))
                link, = graph['jni_candidates']
                self.assertEqual(link['resolution'], 'registration_candidate')
                self.assertEqual(graph['rust']['functions'][link['rust']]['name'], 'imp')
                self.assertFalse(graph['jni_unresolved'])
                self.assertFalse(graph['jni_flow_candidates'])

        # A raw identifier in another function does not shadow the registration.
        callback = 'env.call_static_method("' + BRIDGE_OWNER + '", "receive", "(J)I", &[]);\n'
        rust = (bind(multiline.replace('imp as', 'r#imp as') + callback)
                + 'fn unrelated() { let r#imp = other; }\n')
        self.status_fixture(rust, quoted + '\n @JvmStatic fun `receive`(handle: Long): Int = 0')
        graph = json.loads(self.cli())
        self.assertEqual([r['resolution'] for r in graph['jni_candidates']],
                         ['registration_candidate', 'callback_candidate'])
        self.assertFalse(graph['jni_unresolved'])
        self.assertFalse(graph['jni_flow_candidates'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_trait_references_are_profile_local_and_incomplete_lsif_is_not_unique(self):
        source = '''trait Select { fn which(&self) -> i32; }
struct A;
#[cfg(feature = "one")]
impl Select for A { fn which(&self) -> i32 { 1 } }
#[cfg(not(feature = "one"))]
impl Select for A { fn which(&self) -> i32 { 2 } }
fn concrete() { A.which(); }
fn erased(x: &dyn Select) { x.which(); }
fn gaps() {
    A.which();
    A.which();
    A.which();
    A.which();
    A.which();
}
fn a() {}
'''
        (self.repo / 'a.rs').write_text(source)
        rev = self.commit()
        syntax = json.loads(self.cli())['rust']
        self.assertTrue(all(c['reference_unknown'] == 'lsif_not_supplied' for c in syntax['calls']))
        self.assertEqual(syntax['calls'][0]['resolution'], 'ambiguous')
        lines = source.splitlines()
        for profile, chosen, features in [('host-one', 4, ['one']), ('host-default', 6, [])]:
            with self.subTest(profile=profile):
                rows = [dict(label='metaData', projectRoot='file:///x', version='0.5.0',
                             positionEncoding='utf-16', toolInfo=dict(name='rust-analyzer')),
                        dict(label='document', id=100, uri='file:///x/a.rs')]
                for line in (1, 2, 4, 6, 7, 8, 10, 11, 12, 13):
                    column = lines[line - 1].index('A' if line == 2 else 'which')
                    rows.append(dict(label='range', id=line,
                                     start=dict(line=line - 1, character=column)))
                for group, definitions, references in [
                        (200, [chosen], [7]), (201, [1], [8]), (202, [], [11]),
                        (203, [4, 6], [12]), (204, [chosen, 2], [13])]:
                    for role, ids in [('definitions', definitions), ('references', references)]:
                        if ids:
                            rows.append(dict(label='item', document=100, outV=group,
                                             inVs=ids, property=role))
                cargo = dict(workspace_root='/x', workspace_members=['lib'],
                    resolve=dict(nodes=[dict(id='lib', features=features)]),
                    packages=[dict(id='lib', name='lib', dependencies=[],
                                   targets=[dict(src_path='/x/a.rs')])])
                inputs = {'host.lsif': ''.join(json.dumps(r) + '\n' for r in rows).encode(),
                          'cargo-host.json': json.dumps(cargo).encode()}
                graph = self.compiler_fixture(rev, profile, inputs)
                self.assertEqual(graph['cargo'][0]['features'], features)
                self.assertEqual(graph['evidence']['profile'], profile)
                self.assertEqual(graph['semantic_scope']['rust']['result_type'], 'not_imported')
                self.assertEqual(graph['semantic_scope']['rust']['unobserved_files'], 1)
                data = graph['rust']
                concrete, erased, *gaps = data['calls']
                target = concrete['candidates'][0]
                self.assertEqual(concrete['resolution'], 'rust_analyzer_reference')
                self.assertEqual(concrete['trait_impl_candidates'], [target])
                self.assertEqual(concrete['dispatch_unknown'], 'lsif_reference_only')
                self.assertEqual(data['functions'][target]['line'], chosen)
                member = data['functions'][target]['trait_member']
                self.assertEqual((member['role'], member['trait'], member['self_type']),
                                 ('implementation', 'Select', 'A'))
                self.assertEqual(erased['resolution'], 'rust_analyzer_reference')
                self.assertEqual(data['functions'][erased['candidates'][0]]['line'], 1)
                self.assertEqual(erased['trait_impl_candidates'], [])
                self.assertEqual(erased['dispatch_unknown'], 'trait_declaration_only')
                self.assertEqual([c['reference_unknown'] for c in gaps], [
                    'lsif_reference_missing', 'lsif_definition_missing',
                    'lsif_ambiguous_definition', 'lsif_unmapped_definition',
                    'lsif_range_missing', 'lsif_file_missing'])
                for call in gaps:
                    self.assertEqual(call['resolution'], 'unresolved')
                    self.assertFalse(call['candidates'])
                    self.assertTrue(call['syntax_only']['candidates'])
                    self.assertNotIn('trait_impl_candidates', call)
                symbol = 'rust:' + str(gaps[0]['caller'])
                sliced = self.compiler_fixture(rev, profile, inputs, '--symbol', symbol,
                                               '--revision', rev, '--direction', 'out')
                self.assertFalse(sliced['edges'])
                self.assertEqual(sliced['nodes'][symbol]['reference_gaps'],
                                 {c['reference_unknown']: 1 for c in gaps[:-1]})
                self.cli('--evidence', self.repo / '.git' / 'manifest.json',
                         '--profile', 'other-host', ok=False)
                # Range 7 already has a valid reference to the selected impl.
                # A second group points to the other impl, but its reference
                # item lacks the correct document. Neither group is sufficient.
                for document in ({}, {'document': 101}):
                    with self.subTest(document=document):
                        competing = [
                            dict(label='document', id=101, uri='file:///x/b.rs'),
                            dict(label='item', document=100, outV=205, property='definitions',
                                 inVs=[6 if chosen == 4 else 4]),
                            dict(label='item', outV=205, property='references', inVs=[7],
                                 **document)]
                        lsif = inputs['host.lsif'] + ''.join(
                            json.dumps(r) + '\n' for r in competing).encode()
                        mixed = self.compiler_fixture(rev, profile, inputs | {'host.lsif': lsif})
                        rejected, unaffected = mixed['rust']['calls'][:2]
                        self.assertEqual(rejected['reference_unknown'],
                                         'lsif_reference_document_mismatch')
                        self.assertEqual(rejected['resolution'], 'unresolved')
                        self.assertFalse(rejected['candidates'])
                        self.assertNotIn('trait_impl_candidates', rejected)
                        self.assertEqual(unaffected['resolution'], 'rust_analyzer_reference')
                        self.assertEqual(unaffected['trait_impl_candidates'], [])
        cargo['resolve'] = None
        graph = self.compiler_fixture(rev, 'metadata-only',
                                      {'cargo-host.json': json.dumps(cargo).encode()})
        self.assertIsNone(graph['cargo'][0]['features'])
        self.assertEqual(graph['rust']['calls'][0]['reference_unknown'], 'lsif_not_supplied')
        self.assertNotIn('trait_impl_candidates', graph['rust']['calls'][0])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_k2_ir_overload_and_unobserved_variant_are_not_analysis_api(self):
        shared = ('fun use() = pick(1)\nfun wrongSet() = pick(1)\n'
                  'fun conflict() = pick(1)\nfun missing() = pick(1)\n'
                  'fun opaque() = pick(1)\n')
        prefix = 'fun pick(x: String) = x\n'
        (self.repo / 'Common.kt').write_text(shared)
        for name, body in [('Debug.kt', 'x'), ('Release.kt', '1L')]:
            (self.repo / name).write_text(prefix + 'fun pick(x: Int) = ' + body
                                          + '\nfun extra() = pick(0)\n')
        rev = self.commit()

        row = k2_row
        read = prefix.rindex('x')
        sites = [shared.index('pick', shared.index('fun ' + name + '('))
                 for name in ('use', 'wrongSet', 'conflict', 'missing', 'opaque')]
        for profile, current, other, result, fingerprint in [
                ('debug', 'Debug.kt', 'Release.kt', 'kotlin.Int', 'a' * 64),
                ('release', 'Release.kt', 'Debug.kt', 'kotlin.Long', 'b' * 64)]:
            with self.subTest(profile=profile):
                def call(site, dest, position):
                    return row('call', 'Common.kt', site, site + 7, dest, position,
                               'pick', result, 'false', site + 5)

                observations = (row('file', 'Common.kt') + call(sites[0], current, len(prefix))
                    + call(sites[1], other, len(prefix)) + call(sites[2], current, len(prefix))
                    + call(sites[2], current, 0)
                    + row('unmatched_ir_call', 'Common.kt', sites[4], sites[4] + 7)
                    # Both offsets are valid in tracked files, but only one file
                    # is observed. Its file record intentionally comes last.
                    + row('read', current, read, read + 1, prefix.index('x'))
                    + row('read', other, read, read + 1, prefix.index('x'))
                    + row('file', current))
                inputs = {'kotlin.tsv': observations,
                          'kotlin.tsv.classpath': fingerprint.encode()}
                graph = self.compiler_fixture(rev, profile, inputs)
                self.assertEqual(graph['evidence']['profile'], profile)
                self.assertEqual(graph['evidence']['classpath'], fingerprint)
                scope = graph['semantic_scope']['kotlin']
                self.assertEqual(scope['analysis_api'], 'not_collected')
                self.assertEqual(scope['result_type'], 'ir_call_render_only')
                self.assertTrue(scope['classpath_recorded'])
                self.assertEqual(scope['unobserved_files'], 1)
                data = graph['kotlin']
                self.assertEqual(data['k2_files'], sorted(['Common.kt', current]))
                self.assertEqual(data['ir_events_outside_k2_files'], 1)
                self.assertTrue(all(e['path'] in data['k2_files'] for e in data['ir_events']))
                summaries = graph['kotlin_flow']['by_kotlin_index']
                defuses = [(data['functions'][int(i)]['path'], edge)
                           for i, summary in summaries.items() for edge in summary['data']]
                self.assertEqual(defuses, [(current, ['read', prefix.index('x'), read])])
                selected, wrong, conflict, missing, opaque = data['calls'][:5]
                self.assertEqual(selected['resolution'], 'k2_ir_reference')
                self.assertEqual(selected['result_type'], result)
                self.assertEqual(selected['ir_declaration_offset'], len(prefix))
                self.assertEqual(selected['candidate_count'], 1)
                target = data['functions'][selected['candidates'][0]]
                self.assertEqual((target['path'], target['line']), (current, 2))
                self.assertNotIn('reference_unknown', selected)
                self.assertEqual([c['reference_unknown'] for c in (wrong, conflict, missing, opaque)],
                                 ['k2_target_file_missing', 'k2_conflicting_observations',
                                  'k2_call_missing', 'k2_unmatched_ir_call'])
                extra = {data['functions'][c['caller']]['path']: c for c in data['calls'][5:]}
                self.assertEqual(extra[other]['reference_unknown'], 'k2_file_missing')
                self.assertEqual(extra[current]['reference_unknown'], 'k2_call_missing')
                for rejected in data['calls'][1:]:
                    self.assertFalse(rejected['candidates'])
                    self.assertNotIn('result_type', rejected)
                    self.assertNotIn('ir_declaration_offset', rejected)
                    self.assertTrue(rejected['syntax_only']['candidates'])
                self.cli('--evidence', self.repo / '.git' / 'manifest.json',
                         '--profile', 'release' if profile == 'debug' else 'debug', ok=False)
        syntax = json.loads(self.cli('--incremental'))
        self.assertEqual(syntax['semantic_scope']['kotlin']['result_type'], 'not_observed')
        self.assertTrue(all(c['reference_unknown'] == 'k2_ir_not_supplied'
                            and 'result_type' not in c for c in syntax['kotlin']['calls']))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_k2_legacy_overload_requires_nonempty_call_spans(self):
        path = 'Use.kt'
        source = ('fun pick(x: String) = x\nfun pick(x: Int) = x\n'
                  'fun use() = pick(1)\nfun emptySpan() = pick(1)\n'
                  'fun reversedSpan() = pick(1)\n')
        (self.repo / path).write_text(source)
        rev = self.commit()
        observations = k2_row('file', path)
        for name, width in [('use', 7), ('emptySpan', 0), ('reversedSpan', -1)]:
            site = source.index('pick(1)', source.index('fun ' + name + '('))
            # Legacy rows omit @owner but still identify the same Int overload.
            observations += k2_row('call', path, site, site + width, path,
                                   source.index('fun pick(x: Int)'), 'pick',
                                   'kotlin.Int', 'false', site + 5)
        graph = self.compiler_fixture(rev, 'legacy-spans', {'kotlin.tsv': observations})
        data = graph['kotlin']
        valid, empty, backwards = data['calls']
        self.assertEqual(valid['resolution'], 'k2_ir_reference')
        self.assertEqual(valid['result_type'], 'kotlin.Int')
        self.assertEqual(valid['candidate_count'], 1)
        self.assertEqual(data['functions'][valid['candidates'][0]]['line'], 2)
        self.assertEqual(valid['ir_end'], valid['syntax_end'])
        for call in (empty, backwards):
            with self.subTest(site=call['offset']):
                self.assertEqual(call['reference_unknown'], 'k2_invalid_call_span')
                self.assertEqual(call['resolution'], 'unresolved')
                self.assertEqual(call['candidates'], [])
                self.assertEqual(call['candidate_count'], 0)
                self.assertTrue({'result_type', 'ir_end', 'ir_declaration_offset',
                                 'argument_offsets'}.isdisjoint(call))
                summary = graph['kotlin_flow']['by_kotlin_index'][str(call['caller'])]
                self.assertTrue(summary['unmatched_ir_call'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_k2_outer_operator_cannot_supply_missing_inner_call(self):
        source = ('fun pick(x: Int) = x\n'
                  'operator fun Int.plus(x: String) = x\n'
                  'fun lost(x: String) = pick(1) + x\n'
                  'fun kept(x: Int) = pick(1) + x\n')
        path = 'Common.kt'
        (self.repo / path).write_text(source)
        rev = self.commit()
        lost, kept = source.index('pick(1)'), source.rindex('pick(1)')
        lost_end = source.index('\n', lost)
        kept_end = source.index('\n', kept)
        owner = ('@owner', source.index('fun kept'), kept_end)
        observations = (
            k2_row('file', path)
            # The inner pick is absent; only the enclosing user-defined plus remains.
            + k2_row('call', path, lost, lost_end, '@owner', source.index('fun lost'), lost_end,
                     path, source.index('fun Int.plus'), 'plus', 'kotlin.String', 'false',
                     f'{lost},{lost_end - 1}')
            # The matching inner call must survive a larger unmatched operator.
            + k2_row('unmatched_ir_call', path, kept, kept_end, *owner)
            + k2_row('call', path, kept, kept + 7, *owner, path, 0, 'pick',
                     'kotlin.Int', 'false', kept + 5))
        graph = self.compiler_fixture(rev, 'operators', {'kotlin.tsv': observations})
        data = graph['kotlin']
        rejected, accepted = data['calls']
        self.assertEqual(rejected['syntax_end'], lost + 7)
        self.assertEqual(rejected['reference_unknown'], 'k2_call_span_mismatch')
        self.assertEqual(rejected['resolution'], 'unresolved')
        self.assertFalse(rejected['candidates'])
        self.assertNotIn('result_type', rejected)
        self.assertNotIn('ir_declaration_offset', rejected)
        targets = [data['functions'][e['rejected_target']]['name'] for e in data['ir_events']
                   if e['start'] == lost and 'rejected_target' in e]
        self.assertEqual(targets, ['plus'])
        self.assertEqual(accepted['resolution'], 'k2_ir_reference')
        self.assertEqual(accepted['result_type'], 'kotlin.Int')
        self.assertEqual(accepted['ir_end'], accepted['syntax_end'])
        self.assertEqual(data['functions'][accepted['candidates'][0]]['name'], 'pick')
        self.assertTrue(any(e['kind'] == 'unmatched_ir_call' and e['start'] == kept
                            and e['end'] == kept_end for e in data['ir_events']))

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_k2_direct_native_span_preserves_caller_bounds_but_not_outer_expression(self):
        source = ('package io.github.tinmachine.eidolon\n'
                  'fun within() { val status = NativeBridge.nativeDestroy(1L) }\n'
                  'fun outside() { NativeBridge.nativeDestroy(1L) }\n'
                  'fun operand() = NativeBridge.nativeDestroy(1L) + 1\n')
        (self.repo / 'Use.kt').write_text(source)
        rev = self.status_fixture(STATUS_DIRECT)
        bridge = (self.repo / 'NativeBridge.kt').read_text()
        position = bridge.index('fun nativeDestroy')
        observations = k2_row('file', 'Use.kt') + k2_row('file', 'NativeBridge.kt')
        for name, extra in [('within', 0), ('outside', 1), ('operand', 0)]:
            start = source.index('fun ' + name)
            receiver = source.index('NativeBridge', start)
            site = source.index('nativeDestroy', receiver)
            end = source.index('\n', site) + extra
            observations += k2_row('call', 'Use.kt', site, end, 'NativeBridge.kt',
                                   position, 'nativeDestroy', 'kotlin.Int', 'false',
                                   f"{receiver},{source.index('1L', site)}")
        listing = (b'class io.github.tinmachine.eidolon.NativeBridge {\n'
                   b'  public static native int nativeDestroy(long);\n'
                   b'    descriptor: (J)I\n}\n')
        graph = self.compiler_fixture(rev, 'native-spans',
                                      {'kotlin.tsv': observations, 'bridge.javap': listing})
        data = graph['kotlin']
        within, outside, operand = data['calls']
        for call, extra in [(within, 0), (outside, 1)]:
            caller = data['functions'][call['caller']]
            self.assertEqual(call['resolution'], 'k2_ir_reference')
            self.assertEqual(call['ir_end'], caller['end'] + extra)
            self.assertGreater(call['ir_end'], call['syntax_end'])
            self.assertEqual(call['result_type'], 'kotlin.Int')
        self.assertEqual([(r['caller'], r['call_end']) for r in graph['jni_flow_candidates']],
                         [(within['caller'], within['ir_end'])])
        self.assertEqual(operand['reference_unknown'], 'k2_call_span_mismatch')
        self.assertEqual(operand['resolution'], 'unresolved')
        self.assertFalse(operand['candidates'])
        self.assertNotIn('result_type', operand)
        self.assertNotIn('ir_declaration_offset', operand)

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_k2_source_set_bounds_static_registration_and_callback_edges(self):
        (self.repo / 'Debug.kt').write_text('package demo\nfun debugOnly() = 1\n')
        (self.repo / 'Release.kt').write_text('''package demo
object Bridge {
 @JvmStatic external fun direct()
 @JvmStatic external fun registered()
 @JvmStatic fun receive() {}
}
''')
        (self.repo / 'a.rs').write_text('''#[unsafe(no_mangle)]
pub extern "system" fn Java_demo_Bridge_direct(_: EnvUnowned, _: JClass) {}
extern "system" fn imp(_: EnvUnowned, _: JClass) {}
fn bind(env: Env) {
    env.register_native_methods("demo/Bridge", &[NativeMethod {
        name: "registered".into(), sig: "()V".into(), fn_ptr: imp as *mut _
    }]);
    env.call_static_method("demo/Bridge", "receive", "()V", &[]);
}
''')
        rev = self.commit()
        syntax = json.loads(self.cli())
        release = self.compiler_fixture(rev, 'release',
                                        {'kotlin.tsv': k2_row('file', 'Release.kt')})
        links = release['jni_candidates']
        self.assertEqual(links, syntax['jni_candidates'])
        self.assertEqual([link['resolution'] for link in links],
                         ['short_name_candidate', 'registration_candidate', 'callback_candidate'])
        inputs = {'kotlin.tsv': k2_row('file', 'Debug.kt')}
        debug = self.compiler_fixture(rev, 'debug', inputs)
        self.assertFalse(debug['jni_candidates'])
        self.assertEqual([r['reason'] for r in debug['jni_unresolved']],
                         ['k2_file_missing', 'k2_file_missing'])
        self.assertEqual([r['resolution'] for r in debug['rust']['boundaries']],
                         ['dynamic_unknown', 'dynamic_unknown'])
        self.assertFalse(debug['jni_flow_candidates'])
        for link in links:
            source = 'rust' if link['resolution'] == 'callback_candidate' else 'kotlin'
            for language in ('rust', 'kotlin'):
                symbol = f'{language}:{link[language]}'
                direction = 'out' if language == source else 'in'
                with self.subTest(link=link['resolution'], direction=direction):
                    result = self.compiler_fixture(rev, 'debug', inputs, '--symbol', symbol,
                                                   '--revision', rev, '--direction', direction)
                    self.assertFalse(result['edges'])
                    self.assertEqual(list(result['nodes']), [symbol])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_lsif_type_definitions_are_independent_of_references_and_dispatch(self):
        source = ('trait Select { fn select(&self) -> i32; }\n'
                  'struct Widget;\nstruct Other;\n'
                  'impl Select for Widget { fn select(&self) -> i32 { 1 } }\n'
                  'fn use_select() {\n    let _ = "🌏"; Widget.select();\n'
                  + '    Widget.select();\n' * 8 + '}\nfn a() {}\n')
        (self.repo / 'a.rs').write_text(source)
        rev = self.commit()
        rows = [dict(label='metaData', projectRoot='file:///x', version='0.5.0',
                     positionEncoding='utf-16', toolInfo=dict(name='rust-analyzer')),
                dict(label='document', id=100, uri='file:///x/a.rs')]
        for line, text in enumerate(source.splitlines()[:14], 1):
            if line == 5:
                continue
            token = {2: 'Widget', 3: 'Other'}.get(line, 'select')
            column = len(text[:text.index(token)].encode('utf-16-le')) // 2
            rows.append(dict(label='range', id=line, start=dict(line=line - 1, character=column),
                             end=dict(line=line - 1, character=column + len(token) + (line == 11))))
        rows += [dict(label='document', id=101, uri='file:///x/b.rs')]
        for node in (60, 61, 62):
            rows.append(dict(label='resultSet', id=node))
        for start, end in [(6, 60), (60, 61), (9, 62)]:
            rows.append(dict(label='next', outV=start, inV=end))
        for group, targets, document in [(70, [2], 100), (71, [3], 100),
                                          (72, [2], 101), (73, [2, 99], 100)]:
            rows.extend([dict(label='typeDefinitionResult', id=group),
                         dict(label='item', outV=group, inVs=targets, document=document)])
        for node, group in [(61, 70), (7, 70), (9, 70), (62, 71), (10, 72),
                            (11, 70), (12, 73), (13, 50)]:
            rows.append(dict(label='textDocument/typeDefinition', outV=node, inV=group))
        # The ordinary reference groups are not type results. An explicitly
        # typed group with reference item properties cannot supply references.
        rows.extend([dict(label='referenceResult', id=50), dict(label='referenceResult', id=51),
                     dict(label='typeDefinitionResult', id=74),
                     dict(label='textDocument/typeDefinition', outV=14, inV=74)])
        for group, definition, refs in [(50, 4, [6, 9, 13]), (51, 1, [8]), (74, 4, [14])]:
            for role, ids in [('definitions', [definition]), ('references', refs)]:
                rows.append(dict(label='item', outV=group, inVs=ids, document=100, property=role))
        inputs = {'host.lsif': ''.join(json.dumps(row) + '\n' for row in rows).encode()}
        graph = self.compiler_fixture(rev, 'explicit-types', inputs)
        self.assertEqual(graph['semantic_scope']['rust']['result_type'], 'not_imported')
        self.assertEqual(graph['semantic_scope']['rust']['type_definition'],
                         'lsif_explicit_token_target_only')
        data = graph['rust']
        calls = {c['line']: c for c in data['calls'] if c['spelling'] == 'select'}
        evidence = dict(source='rust_analyzer_lsif_type_definition', path='a.rs',
                        line=2, column=7, end_line=2, end_column=13)
        for line in (6, 7):
            self.assertEqual(calls[line]['type_definition'], evidence)
            self.assertNotIn('type_definition_unknown', calls[line])
        self.assertEqual(calls[6]['trait_impl_candidates'], calls[6]['candidates'])
        self.assertEqual(data['functions'][calls[6]['candidates'][0]]['line'], 4)
        self.assertEqual(calls[6]['dispatch_unknown'], 'lsif_reference_only')
        self.assertEqual(calls[6]['type_unknown'], 'lsif_result_type_not_imported')
        self.assertEqual(calls[7]['reference_unknown'], 'lsif_reference_missing')
        self.assertFalse(calls[7]['candidates'])
        self.assertNotIn('trait_impl_candidates', calls[7])
        self.assertEqual(calls[8]['trait_impl_candidates'], [])
        self.assertEqual(calls[8]['dispatch_unknown'], 'trait_declaration_only')
        for line, reason in [(8, 'definition_missing'), (9, 'conflicting_results'),
                             (10, 'unmapped_target'), (11, 'token_range_missing'),
                             (12, 'ambiguous_target'), (13, 'invalid_result'),
                             (14, 'invalid_result')]:
            with self.subTest(line=line):
                self.assertEqual(calls[line]['type_definition_unknown'], 'lsif_type_' + reason)
                self.assertNotIn('type_definition', calls[line])
        for line in (9, 13):
            self.assertEqual(calls[line]['resolution'], 'rust_analyzer_reference')
            self.assertEqual(calls[line]['candidates'], calls[6]['candidates'])
        self.assertEqual(calls[14]['reference_unknown'], 'lsif_reference_type_result')
        self.assertFalse(calls[14]['candidates'])
        self.assertTrue(all('result_type' not in call for call in calls.values()))
        symbol = f"rust:{calls[6]['caller']}"
        sliced = self.compiler_fixture(rev, 'explicit-types', inputs, '--symbol', symbol,
                                       '--revision', rev, '--direction', 'out')
        self.assertEqual({edge['line'] for edge in sliced['edges']}, {6, 8, 9, 13})
        self.assertEqual([edge['type_definition'] for edge in sliced['edges']
                          if 'type_definition' in edge], [evidence])

        # The query still names 74 after its result vertex is removed.
        # Its item properties alone must not create a reference or impl edge.
        missing_vertex = b''.join((json.dumps(row) + '\n').encode() for row in rows
                                 if not (row['label'] == 'typeDefinitionResult' and row['id'] == 74))
        changed_graph = self.compiler_fixture(rev, 'explicit-types', {'host.lsif': missing_vertex})
        changed_calls = {c['line']: c for c in changed_graph['rust']['calls']
                         if c['spelling'] == 'select'}
        rejected = changed_calls[14]
        self.assertEqual(rejected['type_definition_unknown'], 'lsif_type_invalid_result')
        self.assertEqual(rejected['reference_unknown'], 'lsif_reference_type_result')
        self.assertEqual(rejected['resolution'], 'unresolved')
        self.assertEqual(rejected['candidate_count'], 0)
        self.assertFalse(rejected['candidates'])
        self.assertTrue({'type_definition', 'result_type', 'trait_impl_candidates',
                         'dispatch_unknown'}.isdisjoint(rejected))
        # Group 50 is also named by a type query, but has a referenceResult.
        for line in (6, 13):
            self.assertEqual(changed_calls[line], calls[line])

        def check(changed, expected=None, target=evidence):
            payload = ''.join(json.dumps(row) + '\n' for row in changed).encode()
            result = self.compiler_fixture(rev, 'explicit-types', {'host.lsif': payload})
            call = next(c for c in result['rust']['calls'] if c['line'] == 6
                        and c['spelling'] == 'select')
            for field in ('resolution', 'candidates', 'trait_impl_candidates', 'dispatch_unknown'):
                self.assertEqual(call[field], calls[6][field])
            self.assertNotIn('result_type', call)
            if expected is None:
                self.assertEqual(call['type_definition'], target)
                self.assertNotIn('type_definition_unknown', call)
            else:
                self.assertEqual(call['type_definition_unknown'], expected)
                self.assertNotIn('type_definition', call)

        split = source.splitlines()[5].index('🌏') + 1
        past_eof = len(source.splitlines()) + 1
        for label, line, start, end in [('line', past_eof, 7, 13),
                                        ('start column', 1, 100, 101),
                                        ('end column', 1, 7, 100),
                                        ('surrogate pair', 5, split, split + 1)]:
            with self.subTest(boundary=label):
                check([dict(row, start=dict(line=line, character=start),
                            end=dict(line=line, character=end))
                       if row['label'] == 'range' and row['id'] == 2 else row for row in rows],
                      'lsif_type_target_out_of_bounds')

        for identifier in (2, 6):  # Type target and queried selector, respectively.
            with self.subTest(contains=identifier):
                correct = dict(label='contains', outV=100, inVs=[identifier])
                wrong = dict(correct, outV=101)
                check(rows + [correct])
                check(rows + [wrong], 'lsif_type_document_mismatch')
                check(rows + [correct, wrong], 'lsif_type_document_mismatch')

        # Keep the selector and reference in a.rs; vary only the URI for
        # the tracked target so a type rejection cannot hide a lost reference.
        for uri in ('file:///x/b.rs', 'file://other-host/x/b.rs', 'https:///x/b.rs'):
            with self.subTest(uri=uri):
                target_range = dict(label='range', id=90, start=dict(line=0, character=7),
                                    end=dict(line=0, character=8))
                changed = []
                for row in rows:
                    if row['label'] == 'document' and row['id'] == 101:
                        changed.extend([dict(row, uri=uri), target_range,
                                        dict(label='contains', outV=101, inVs=[90])])
                    elif row['label'] == 'item' and row['outV'] == 70:
                        changed.append(dict(row, document=101, inVs=[90]))
                    else:
                        changed.append(row)
                check(changed, None if uri == 'file:///x/b.rs' else 'lsif_type_unmapped_target',
                      dict(evidence, path='b.rs', line=1, end_line=1, end_column=8))
                if uri == 'file:///x/b.rs':
                    # Put the conflicting document immediately before range 90.
                    # The older local mapping must not authorize the range.
                    index = changed.index(target_range)
                    for other in ('file://other-host/x/b.rs', 'file:///x/a.rs'):
                        with self.subTest(conflicting_uri=other):
                            duplicate = dict(label='document', id=101, uri=other)
                            check(changed[:index] + [duplicate] + changed[index:],
                                  'lsif_type_document_conflict')

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_lsif_type_definition_id_conflict_result_conflict_and_missing_start(self):
        source = ('trait Select { fn select(&self) -> i32; }\nstruct Widget;\nstruct Other;\n'
                  'impl Select for Widget { fn select(&self) -> i32 { 1 } }\n'
                  'fn use_select() {\n    Widget.select();\n    Widget.select();\n}\n')
        (self.repo / 'a.rs').write_text(source)
        rev = self.commit()

        def observe(case):
            rows = [dict(label='metaData', projectRoot='file:///x', version='0.5.0',
                         positionEncoding='utf-16', toolInfo=dict(name='rust-analyzer')),
                    dict(label='document', id=100, uri='file:///x/a.rs')]
            duplicate = case in ('duplicate', 'separate', 'competing', 'unrelated')
            for line in (2, 4, 6, 7):
                token = 'Widget' if line == 2 else 'select'
                column = source.splitlines()[line - 1].index(token)
                identifier = 6 if duplicate and line == 7 else line
                row = dict(label='range', id=identifier,
                           start=dict(line=line - 1, character=column),
                           end=dict(line=line - 1, character=column + len(token)))
                if line == 2 and case == 'missing':
                    del row['start']
                if line == 2 and case in ('start', 'end'):
                    row[case] = 1
                rows.append(row)
            rows.extend([dict(label='referenceResult', id=50),
                         dict(label='item', outV=50, inVs=[4], document=100, property='definitions'),
                         dict(label='item', outV=50, inVs=[6], document=100, property='references'),
                         dict(label='resultSet', id=60), dict(label='next', outV=6, inV=60),
                         dict(label='typeDefinitionResult', id=70),
                         dict(label='item', outV=70, inVs=[2], document=100),
                         dict(label='textDocument/typeDefinition', outV=60, inV=70)])
            if not duplicate:
                rows.append(dict(label='textDocument/typeDefinition', outV=7, inV=70))
            if case.endswith('Result'):
                rows.append(dict(label=case, id=70))
            if case == 'no_id':
                rows.append(dict(label='definitionResult'))
            if case == 'partial_declaration':
                for entry in rows:
                    if entry.get('outV') == 70:
                        entry['inVs'] = [4]
                rows.append(dict(label='range', id=4, start=rows[3]['start']))
            if case == 'mismatched':
                rows.extend([dict(label='document', id=101, uri='file:///x/b.rs'),
                             dict(label='range', id=6, start=dict(line=0, character=0),
                                  end=dict(line=0, character=6)),
                             dict(label='referenceResult', id=51),
                             dict(label='item', outV=51, inVs=[6], document=102, property='references')])
            if case == 'other_file':
                for entry in rows:
                    if entry.get('outV') == 70:
                        entry.update(document=101, inVs=[4])
                rows.extend([dict(label='document', id=101, uri='file:///x/b.rs'),
                             dict(label='range', id=4, start=dict(line=0, character=7),
                                  end=dict(line=0, character=8))])
            if case == 'no_query':
                rows = [r for r in rows if r['label'] != 'textDocument/typeDefinition']
                rows.append(dict(label='definitionResult', id=50))
            if case == 'repeat':
                rows.extend([r for r in rows if r.get('id') in (6, 50)])
            if case in ('separate', 'competing', 'unrelated'):
                rows.insert(2, dict(label='range', id=80, start=dict(line=5, character=11),
                                 end=dict(line=5, character=19)))
                for row in rows:
                    if row.get('property') == 'references':
                        row['inVs'] = [80]
            if case in ('competing', 'unrelated'):
                document = 100 if case == 'competing' else 101
                rows += [dict(label='document', id=101, uri='file:///x/b.rs'),
                         dict(label='referenceResult', id=51),
                         dict(label='item', outV=51, inVs=[6], document=document, property='references')]
            if case in ('middle', 'declaration', 'late_declaration'):
                identifier = 60 if case == 'middle' else 4
                at = len(rows) if case == 'late_declaration' else 2
                rows.insert(at, dict(label='range', id=identifier, start=dict(line=0, character=18),
                                     end=dict(line=0, character=24)))
            payload = ''.join(json.dumps(row) + '\n' for row in rows).encode()
            graph = self.compiler_fixture(rev, case, {'host.lsif': payload})
            return {c['line']: c for c in graph['rust']['calls'] if c['spelling'] == 'select'}

        for case, reason in [('normal', None), ('duplicate', 'lsif_type_ambiguous_range'),
                             ('separate', 'lsif_type_ambiguous_range'),
                             ('unrelated', 'lsif_type_ambiguous_range'),
                             ('competing', 'lsif_type_ambiguous_range'), ('repeat', None),
                             ('middle', 'lsif_type_invalid_next'),
                             ('declaration', None), ('late_declaration', None),
                             ('referenceResult', 'lsif_type_conflicting_results'),
                             ('definitionResult', 'lsif_type_conflicting_results'),
                             ('no_id', None), ('mismatched', 'lsif_type_ambiguous_range'),
                             ('partial_declaration', 'lsif_type_unmapped_target'),
                             ('other_file', 'lsif_type_unmapped_target'),
                             ('no_query', 'lsif_type_definition_missing'),
                             ('start', 'lsif_type_unmapped_target'),
                             ('end', 'lsif_type_unmapped_target'),
                             ('missing', 'lsif_type_unmapped_target')]:
            with self.subTest(case=case):
                calls = observe(case)
                for line in (6, 7):
                    if reason and (case not in ('middle', 'mismatched') or line == 6):
                        self.assertNotIn('type_definition', calls[line])
                        self.assertEqual(calls[line]['type_definition_unknown'], reason)
                    else:
                        self.assertEqual(calls[line]['type_definition']['line'], 2)
                if case in ('duplicate', 'competing'):
                    for line in (6, 7):
                        self.assertEqual(calls[line]['reference_unknown'], 'lsif_ambiguous_range')
                        self.assertNotIn('trait_impl_candidates', calls[line])
                elif case == 'mismatched':
                    self.assertEqual(calls[6]['reference_unknown'], 'lsif_reference_document_mismatch')
                    self.assertNotIn('trait_impl_candidates', calls[6])
                elif case in ('declaration', 'late_declaration'):
                    self.assertEqual(calls[6]['reference_unknown'], 'lsif_unmapped_definition')
                    self.assertNotIn('trait_impl_candidates', calls[6])
                else:
                    self.assertEqual(calls[6]['resolution'], 'rust_analyzer_reference')
                    self.assertTrue(calls[6]['trait_impl_candidates'])

    @unittest.skipUnless(HAS_PARSERS, 'install native-deep optional parsers')
    def test_utf16_lsif_and_ambiguous_names(self):
        (self.repo / 'a.rs').write_text('fn a() {}\nmod m { fn a() {} }\n')
        (self.repo / 'b.rs').write_text('fn b() { let _ = "🌏"; a(); }\n')
        rev = self.commit()
        call = json.loads(self.cli())['rust']['calls'][0]
        self.assertEqual(call['column'], len('fn b() { let _ = "🌏"; '.encode('utf-16-le')) // 2)
        self.assertEqual(call['resolution'], 'ambiguous')
        lsif = self.repo / 'host.lsif'
        rows = [dict(label='metaData', projectRoot='file:///x', version='0.5.0',
                     positionEncoding='utf-16', toolInfo=dict(name='rust-analyzer'))]
        for ix, file, column, role in [(1, 'a.rs', 3, 'definitions'),
                                       (2, 'b.rs', call['column'], 'references')]:
            rows.extend([dict(label='document', id=ix, uri='file:///x/' + file),
                         dict(label='range', id=ix+2, start=dict(line=0, character=column)),
                         dict(label='item', document=ix, outV=5, inVs=[ix+2], property=role)])
        lsif.write_text(''.join(json.dumps(r) + '\n' for r in rows))
        manifest = self.repo / 'manifest.json'
        manifest.write_text(json.dumps(dict(schema=1, revision=rev, profile='fixture',
            producer='test', inputs={'host.lsif': hashlib.sha256(lsif.read_bytes()).hexdigest()})))
        graph = json.loads(self.cli('--profile', 'fixture', '--evidence', manifest))
        self.assertEqual(graph['rust']['calls'][0]['candidates'], [0])
        self.assertEqual(graph['rust']['calls'][0]['resolution'], 'rust_analyzer_reference')
        self.assertEqual(graph['rust']['calls'][0]['type_definition_unknown'],
                         'lsif_type_definition_missing')
        self.assertNotIn('type_definition', graph['rust']['calls'][0])
