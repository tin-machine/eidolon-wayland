"""Native profile integration checks, including degradation without optional wheels."""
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

    def cli(self, *args, ok=True, isolated=False):
        proc = subprocess.run([sys.executable, *(['-S'] if isolated else []),
                               CLI, 'native-deep', *args], cwd=self.repo, capture_output=True)
        self.assertEqual(proc.returncode, 0 if ok else 2, proc.stderr)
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

    def status_fixture(self, rust, declaration='@JvmStatic external fun nativeDestroy(handle: Long): Int'):
        bridge = self.repo / 'native/android/src/bridge.rs'
        bridge.parent.mkdir(parents=True, exist_ok=True)
        bridge.write_text(rust)
        (self.repo / 'NativeBridge.kt').write_text(
            'package io.github.tinmachine.eidolon\nobject NativeBridge {\n ' + declaration + '\n}\n')
        return self.commit()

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
