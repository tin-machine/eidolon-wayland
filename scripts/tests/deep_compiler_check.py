"""Opt-in offline compiler smoke test. Creates a temporary crate, never builds the target."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

SCRIPTS = Path(__file__).resolve().parents[1]
RUST = """pub trait Select { fn which(&self) -> i32; }
pub struct A;
pub struct B;
impl Select for A { fn which(&self) -> i32 { 1 } }
impl Select for B { fn which(&self) -> i32 { 2 } }
pub fn check() -> i32 { A.which() + B.which() }
"""
KOTLIN = """package demo
fun which(value: Int): Int = value
fun which(value: String): Int = value.length
fun check(): Int = which(1) + which("value")
"""


def check():
    cp = os.environ['DEEP_K2_CLASSPATH']
    with tempfile.TemporaryDirectory() as work:
        root = Path(work)
        repo = root / 'src'
        repo.mkdir()
        (repo / 'Cargo.toml').write_text(
            '[package]\nname="native_check"\nversion="0.1.0"\nedition="2024"\n[lib]\npath="lib.rs"\n')
        (repo / 'lib.rs').write_text(RUST)
        (repo / 'Check.kt').write_text(KOTLIN)
        env = dict(os.environ, CARGO_NET_OFFLINE='true', CARGO_TARGET_DIR=str(root / 'target'),
                   DEEP_K2_OUTPUT=str(root / 'kotlin.tsv'), GIT_CONFIG_GLOBAL=os.devnull,
                   GIT_CONFIG_NOSYSTEM='1')

        def run(*args, stdout=subprocess.PIPE):
            return subprocess.run(args, cwd=repo, env=env, check=True, stdout=stdout).stdout

        run('git', 'init', '-q')
        run('cargo', 'generate-lockfile', '--offline')
        run('git', 'add', '.')
        run('git', '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
            'commit', '-qm', 'fixture')
        sha = run('git', 'rev-parse', 'HEAD').decode().strip()
        with (root / 'host.lsif').open('wb') as output:
            run('rust-analyzer', 'lsif', '--exclude-vendored-libraries', '.', stdout=output)
        k2 = ['java', '-cp', cp, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
              '-no-reflect', '-no-stdlib', '-cp', cp]
        plugin = root / 'plugin'
        registration = plugin / 'META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar'
        registration.parent.mkdir(parents=True)
        registration.write_text('deep.Registrar\n')
        run(*k2, '-d', plugin, SCRIPTS / 'DeepK2.kt')
        jar = root / 'plugin.jar'
        run('jar', 'cf', jar, '-C', plugin, '.')
        run(*k2, '-Xplugin=' + str(jar), '-d', root / 'classes', 'Check.kt')
        inputs = {f: hashlib.sha256((root / f).read_bytes()).hexdigest()
                  for f in ('host.lsif', 'kotlin.tsv')}
        manifest = root / 'manifest.json'
        manifest.write_text(json.dumps(dict(schema=1, revision=sha, profile='fixture',
                                             producer='offline-fixture', inputs=inputs)))
        graph = json.loads(run(sys.executable, SCRIPTS / 'deep_structure.py', 'native-deep',
                               '--evidence', manifest, '--profile', 'fixture'))
        for lang, expected, kind in [('rust', [4, 5], 'rust_analyzer_reference'),
                                     ('kotlin', [2, 3], 'k2_ir_reference')]:
            data = graph[lang]
            observed = [data['functions'][c['candidates'][0]]['line']
                        for c in data['calls'] if c['spelling'] == 'which'
                        and c['resolution'] == kind]
            print(lang, 'observed:', observed, 'expected:', expected)
            if observed != expected:
                raise SystemExit('compiler fixture mismatch: ' + lang)


if __name__ == '__main__':
    check()
