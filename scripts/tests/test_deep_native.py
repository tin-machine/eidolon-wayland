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
