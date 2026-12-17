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
# Standalone ABI fixture, not the product bridge. Compile only; never load or call it.
HANDLE_RUST = """#![allow(non_camel_case_types, non_snake_case)]
#[repr(transparent)]
#[derive(Clone, Copy)]
pub struct EnvUnowned(usize);
#[repr(transparent)]
pub struct JClass(usize);
#[repr(transparent)]
pub struct JString(usize);
pub type jlong = i64;
pub type jint = i32;
struct RuntimeHandle { handle: i64 }
impl Drop for RuntimeHandle {
    fn drop(&mut self) { std::hint::black_box(self.handle); }
}
struct Guard { env: EnvUnowned }
impl Drop for Guard {
    fn drop(&mut self) { assert!(self.env.0 != 0); }
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_tinmachine_eidolon_NativeBridge_nativeCreate(
    _: EnvUnowned, _: JClass, _: JString,
) -> jlong { 17 }
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_tinmachine_eidolon_NativeBridge_nativeDestroy(
    env: EnvUnowned, _: JClass, handle: jlong,
) -> jint {
    {
        let _carrier = RuntimeHandle { handle };
        let _guard = Guard { env };
    }
    0
}
"""
KOTLIN = """package io.github.tinmachine.eidolon
fun which(value: Int): Int = value
fun which(value: String): Int = value.length
fun check(): Int = which(1) + which("value")
object NativeBridge {
    init {
        bridgeReentry()
        relay()
        aliasRelay(this)
        cycleRelay(true)
        plainRelay()
        warmRelay()
    }
    @JvmStatic external fun nativeCreate(config: String): Long
    @JvmStatic external fun nativeDestroy(handle: Long): Int
}
fun directHandle() {
    val h = NativeBridge.nativeCreate("fixture")
    "value=literal"
    NativeBridge.nativeDestroy(h)
}
fun capturedHandle() {
    val h = NativeBridge.nativeCreate("fixture")
    class Deferred {
        init { NativeBridge.nativeDestroy(h) }
    }
}
fun bridgeReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun relay() { indirectReentry() }
fun indirectReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun aliasRelay(b: NativeBridge) { aliasReentry(b) }
fun aliasReentry(b: NativeBridge) {
    val h = b.nativeCreate("fixture")
    b.nativeDestroy(h)
}
fun fileReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun cycleRelay(again: Boolean) {
    if (again) cycleRelay(false) else cycleReentry()
}
fun cycleReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
class Probe {
    override fun toString(): String {
        templateReentry(this)
        return "probe"
    }
}
fun templateReentry(p: Probe) {
    val h = NativeBridge.nativeCreate("fixture")
    "value=$p"
    NativeBridge.nativeDestroy(h)
}
fun positionlessWrite(): Int {
    var probe = 0
    probe = 1
    return probe
}
fun positionlessReturn(result: Unit) {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun positionlessThrow(cause: Throwable) {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun positionlessConstructor() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun positionedConstructor() {
    val h = NativeBridge.nativeCreate("fixture")
    Reenter()
    NativeBridge.nativeDestroy(h)
}
fun emptySpanConstructor() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun misplacedThrow(cause: Throwable) {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun nestedSpanConstructor() {
    val h = NativeBridge.nativeCreate("fixture")
    fun localMarker() {}
    NativeBridge.nativeDestroy(h)
}
fun objectReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    ReenterOnAccess
    NativeBridge.nativeDestroy(h)
}
fun enumReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    Gate.ENTRY
    NativeBridge.nativeDestroy(h)
}
fun staticReadReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    FieldGate.value
    NativeBridge.nativeDestroy(h)
}
fun staticWriteReentry() {
    val h = NativeBridge.nativeCreate("fixture")
    FieldGate.value = 1
    NativeBridge.nativeDestroy(h)
}
suspend fun quietSuspendHandle() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
object OpaqueInit {
    init { System.nanoTime() }
    fun touch() {}
}
fun opaqueInitProbe() { OpaqueInit.touch() }
object LongInit {
    init { hop0() }
    fun touch() {}
}
fun longInitProbe() { LongInit.touch() }
enum class Gate {
    ENTRY;
    init { enumReentry() }
}
object ReenterOnAccess {
    init { objectReentry() }
}
class Reenter {
    init {
        positionlessConstructor()
        emptySpanConstructor()
        nestedSpanConstructor()
    }
}
"""

HANDLE_BOUNDARIES = """package io.github.tinmachine.eidolon
fun safeCastHandle(value: Any) {
    val h = NativeBridge.nativeCreate("fixture")
    value as? String
    NativeBridge.nativeDestroy(h)
}
fun checkedCastHandle(value: Any) {
    val h = NativeBridge.nativeCreate("fixture")
    value as String
    NativeBridge.nativeDestroy(h)
}
fun implicitNotNullHandle(value: String?) {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
fun finallyHandle(cause: Throwable) {
    val h = NativeBridge.nativeCreate("fixture")
    try {
        throw cause
    } finally {
        NativeBridge.nativeDestroy(h)
    }
}
private suspend fun pauseFixture(): Unit = kotlin.coroutines.suspendCoroutine { _ -> }
suspend fun resumedHandle() {
    val h = NativeBridge.nativeCreate("fixture")
    pauseFixture()
    NativeBridge.nativeDestroy(h)
}
private suspend fun resumeFixture(schedule: (kotlin.coroutines.Continuation<Unit>) -> Unit): Unit =
    kotlin.coroutines.suspendCoroutine(schedule)
suspend fun finallyAfterSuspend(schedule: (kotlin.coroutines.Continuation<Unit>) -> Unit) {
    val h = NativeBridge.nativeCreate("fixture")
    try {
        resumeFixture(schedule)
    } finally {
        NativeBridge.nativeDestroy(h)
    }
}
suspend fun positionlessSuspendHandle() {
    val h = NativeBridge.nativeCreate("fixture")
    NativeBridge.nativeDestroy(h)
}
"""

# The 33rd distinct function exceeds the initializer search budget. Keep
# this receiver independent of NativeBridge and its positive control.
KOTLIN += ''.join(f'fun hop{i}() {{ hop{i + 1}() }}\n' for i in range(32))
KOTLIN += 'fun hop32() {}\n'

# Test-only IR pass preceding the real producer. Remove the assignment span and
# insert positionless exits and a recursive constructor call, not synthetic TSV rows.
OFFSET_PROBE = """@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package fixture

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irCallConstructor
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irSet
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.IrThrowImpl
import org.jetbrains.kotlin.ir.expressions.impl.IrTypeOperatorCallImpl
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

class OffsetProbe : CompilerPluginRegistrar(), IrGenerationExtension {
    override val supportsK2 = true
    override val pluginId = "fixture.offsets"
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(this@OffsetProbe)
    }
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val declarations = moduleFragment.files.flatMap { it.declarations }
        val functions = declarations.filterIsInstance<IrSimpleFunction>()
        val fn = functions.single { it.name.asString() == "positionlessWrite" }
        val statements = (fn.body as IrBlockBody).statements
        val write = statements.filterIsInstance<IrSetValue>().single()
        val builder = DeclarationIrBuilder(pluginContext, fn.symbol, -1, -1)
        val synthetic = builder.irSet(write.symbol, write.value)
        check(synthetic.startOffset < 0 && synthetic.endOffset < 0)
        statements[statements.indexOf(write)] = synthetic
        for (name in listOf("positionlessReturn", "positionlessThrow")) {
            val owner = functions.single { it.name.asString() == name }
            val body = (owner.body as IrBlockBody).statements
            check(body.size >= 2 && body.first() is IrVariable)
            val ir = DeclarationIrBuilder(pluginContext, owner.symbol, -1, -1)
            val value = ir.irGet(owner.parameters.single())
            val exit = if (name == "positionlessReturn") {
                ir.irReturn(value)
            } else {
                IrThrowImpl(-1, -1, pluginContext.irBuiltIns.nothingType, value)
            }
            check(exit.startOffset < 0 && exit.endOffset < 0)
            body.add(1, exit)
        }
        // Inject the checked IR operator itself: unlike a source-level !!,
        // this cannot pass the test by producing a separate unmatched IrCall.
        val nullOwner = functions.single { it.name.asString() == "implicitNotNullHandle" }
        val nullBody = (nullOwner.body as IrBlockBody).statements
        val local = nullBody.first() as IrVariable
        // K2 may wrap an unused Int result in a Unit coercion.
        val destroyCalls = mutableListOf<IrCall>()
        val findDestroy = object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (element is IrCall && element.symbol.isBound &&
                    element.symbol.owner.name.asString() == "nativeDestroy") {
                    destroyCalls.add(element)
                }
                element.acceptChildrenVoid(this)
            }
        }
        nullBody[1].accept(findDestroy, null)
        val destroy = destroyCalls.single()
        val pos = local.endOffset
        check(pos >= 0 && pos < destroy.startOffset)
        val nullableRead = DeclarationIrBuilder(pluginContext, nullOwner.symbol, pos, pos + 1)
            .irGet(nullOwner.parameters.single())
        val stringType = pluginContext.irBuiltIns.stringType
        nullBody.add(1, IrTypeOperatorCallImpl(pos, pos + 1, stringType,
            IrTypeOperator.IMPLICIT_NOTNULL, stringType, nullableRead))

        val suspendOwner = functions.single { it.name.asString() == "positionlessSuspendHandle" }
        val pause = functions.single { it.name.asString() == "pauseFixture" }
        val suspendCall = DeclarationIrBuilder(pluginContext, suspendOwner.symbol, -1, -1)
            .irCall(pause.symbol)
        check(pause.isSuspend && suspendCall.startOffset < 0 && suspendCall.endOffset < 0)
        val suspendBody = (suspendOwner.body as IrBlockBody).statements
        check(suspendBody.size >= 2 && suspendBody.first() is IrVariable)
        suspendBody.add(1, suspendCall)

        // No syntax call site or argument offsets can reveal this recursive boundary.
        val target = functions.single { it.name.asString() == "positionlessConstructor" }
        val reenter = declarations.filterIsInstance<IrClass>().single {
            it.name.asString() == "Reenter"
        }
        val ctor = reenter.declarations.filterIsInstance<IrConstructor>().single()
        val call = DeclarationIrBuilder(pluginContext, target.symbol, -1, -1)
            .irCallConstructor(ctor.symbol, emptyList())
        check(call.startOffset < 0 && call.endOffset < 0 && call.arguments.isEmpty())
        val body = (target.body as IrBlockBody).statements
        check(body.size >= 2 && body.first() is IrVariable)
        body.add(1, call)

        // Nonnegative but empty: the recursive call must veto its actual caller.
        val empty = functions.single { it.name.asString() == "emptySpanConstructor" }
        val emptyCall = DeclarationIrBuilder(pluginContext, empty.symbol, 0, 0)
            .irCallConstructor(ctor.symbol, emptyList())
        check(emptyCall.startOffset == 0 && emptyCall.endOffset == 0 && emptyCall.arguments.isEmpty())
        val emptyBody = (empty.body as IrBlockBody).statements
        check(emptyBody.size >= 2 && emptyBody.first() is IrVariable)
        emptyBody.add(1, emptyCall)

        // The call executes in the outer function but carries the complete
        // source span of a local function inside it.
        val outer = functions.single { it.name.asString() == "nestedSpanConstructor" }
        val outerBody = (outer.body as IrBlockBody).statements
        val marker = outerBody.filterIsInstance<IrSimpleFunction>().single {
            it.name.asString() == "localMarker"
        }
        check(outerBody.first() is IrVariable && outer.startOffset < marker.startOffset &&
            marker.startOffset < marker.endOffset && marker.endOffset < outer.endOffset)
        val nestedCall = DeclarationIrBuilder(pluginContext, outer.symbol,
            marker.startOffset, marker.endOffset).irCallConstructor(ctor.symbol, emptyList())
        check(nestedCall.startOffset == marker.startOffset && nestedCall.endOffset == marker.endOffset)
        outerBody.add(1, nestedCall)

        // A nonempty span belonging to the positive fixture must not veto that fixture.
        val direct = functions.single { it.name.asString() == "directHandle" }
        val misplaced = functions.single { it.name.asString() == "misplacedThrow" }
        check(direct.startOffset >= 0 && direct.startOffset < direct.endOffset &&
            direct.endOffset <= misplaced.startOffset)
        val cause = DeclarationIrBuilder(pluginContext, misplaced.symbol, -1, -1)
            .irGet(misplaced.parameters.single())
        val misplacedExit = IrThrowImpl(direct.startOffset, direct.endOffset,
            pluginContext.irBuiltIns.nothingType, cause)
        val misplacedBody = (misplaced.body as IrBlockBody).statements
        check(misplacedBody.size >= 2 && misplacedBody.first() is IrVariable)
        misplacedBody.add(1, misplacedExit)
    }
}
"""


def check(*, inherited=False, implements_boot=False):
    cp = os.environ['DEEP_K2_CLASSPATH']
    with tempfile.TemporaryDirectory() as work:
        root = Path(work)
        repo = root / 'src'
        repo.mkdir()
        (repo / 'Cargo.toml').write_text(
            '[package]\nname="native_check"\nversion="0.1.0"\nedition="2024"\n[lib]\npath="lib.rs"\n')
        (repo / 'lib.rs').write_text(RUST)
        source = KOTLIN
        if inherited:
            # Move the only relay() invocation out of init and into delegation.
            # The base body is deliberately not part of the supported traversal.
            source = source.replace('        relay()\n', '').replace(
                'object NativeBridge {',
                'object NativeBridge : Base(relay()) {')
            # Keep the extra class separate from the bridge declaration and
            # give its initializer an explicit member boundary in the syntax tree.
            source += """
open class Base(x: Unit) {
    init {
        directHandle()
    }
}
"""
        elif implements_boot:
            # The only relay() invocation is in the superinterface's
            # initialization, not in NativeBridge or a constructor argument.
            source = source.replace('        relay()\n', '').replace(
                'object NativeBridge {', 'object NativeBridge : Boot {')
            source += """
interface Boot {
    fun touch() {}
    companion object {
        init {
            relay()
        }
    }
}
"""
        (repo / 'Check.kt').write_text(source)
        (repo / 'Flow.kt').write_text(HANDLE_BOUNDARIES)
        (repo / 'Plain.kt').write_text("""package io.github.tinmachine.eidolon
fun plainRelay() {}
""")
        (repo / 'Relay.kt').write_text("""package io.github.tinmachine.eidolon
val warm = fileReentry()
fun warmRelay() {}
""")
        # Supply Java field symbols to K2 without loading the class. The field
        # is mutable so neither access can be replaced by a compile-time constant.
        (repo / 'FieldGate.java').write_text("""package io.github.tinmachine.eidolon;
public final class FieldGate {
    public static int value;
    static {
        CheckKt.staticReadReentry();
        CheckKt.staticWriteReentry();
    }
}
""")
        model = repo / 'native/model/src/lib.rs'
        model.parent.mkdir(parents=True)
        model.write_text(HANDLE_RUST)
        env = dict(os.environ, CARGO_NET_OFFLINE='true', CARGO_TARGET_DIR=str(root / 'target'),
                   DEEP_SOURCE_ROOT=str(repo), DEEP_K2_OUTPUT=str(root / 'kotlin.tsv'),
                   GIT_CONFIG_GLOBAL=os.devnull,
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
        probe_source = root / 'OffsetProbe.kt'
        probe_source.write_text(OFFSET_PROBE)
        registration.write_text('fixture.OffsetProbe\ndeep.Registrar\n')
        run(*k2, '-d', plugin, probe_source, SCRIPTS / 'DeepK2.kt')
        jar = root / 'plugin.jar'
        run('jar', 'cf', jar, '-C', plugin, '.')
        if implements_boot:
            k2.append('-jvm-default=enable')
        run(*k2, '-Xplugin=' + str(jar), '-d', root / 'classes',
            'Check.kt', 'Flow.kt', 'Plain.kt', 'Relay.kt', 'FieldGate.java')
        bridge = root / 'classes/io/github/tinmachine/eidolon/NativeBridge.class'
        (root / 'bridge.javap').write_bytes(run('javap', '-p', '-s', '-c', bridge))
        if implements_boot:
            boot = run('javap', '-p', '-c', bridge.with_name('Boot.class'),
                       bridge.with_name('Boot$Companion.class'))
            if b'public default void touch();' not in boot or b'CheckKt.relay:()V' not in boot:
                raise SystemExit('K2 superinterface fixture lacks default method or relay call')
        run('rustc', '--edition=2024', '--crate-type=lib', '-Cpanic=unwind',
            '-Copt-level=0', '--emit=mir=' + str(root / 'model.mir'),
            'native/model/src/lib.rs')
        inputs = {f: hashlib.sha256((root / f).read_bytes()).hexdigest()
                  for f in ('host.lsif', 'kotlin.tsv', 'bridge.javap', 'model.mir')}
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
        rust = graph['rust']
        which = [c for c in rust['calls'] if c['spelling'] == 'which']
        if (len(which) != 2 or any(c.get('trait_impl_candidates') != c['candidates']
                or c.get('dispatch_unknown') != 'lsif_reference_only' for c in which)
                or [rust['functions'][c['candidates'][0]]['trait_member']['self_type']
                    for c in which] != ['A', 'B']):
            raise SystemExit('LSIF trait implementation evidence mismatch')
        results = [c.get('result_type') for c in graph['kotlin']['calls']
                   if c['spelling'] == 'which' and c['resolution'] == 'k2_ir_reference']
        if (results != ['kotlin.Int', 'kotlin.Int']
                or graph['semantic_scope']['kotlin']['analysis_api'] != 'not_collected'):
            raise SystemExit('K2 IR call result evidence mismatch')
        # The captured call must lack local evidence. Control and constructor
        # probes retain direct local evidence but must not produce a handle path.
        kotlin = graph['kotlin']
        index, probe = next((i, fn) for i, fn in enumerate(kotlin['functions'])
                            if fn['name'] == 'positionlessWrite')
        summary = graph['kotlin_flow']['by_kotlin_index'][str(index)]
        definitions = [dst for kind, _, dst in summary['data'] if kind == 'define']
        if (len(definitions) != 1 or not summary.get('unmapped_ir_event')
                or not any(e['kind'] == 'write' and e['path'] == probe['path']
                           and e['start'] < 0 and e['operands'] == [str(definitions[0])]
                           for e in kotlin['ir_events'])):
            raise SystemExit('K2 positionless write lost its declaration evidence')
        # A missing or partially parsed bridge is not negative flow evidence.
        for method in ('nativeCreate', 'nativeDestroy'):
            declarations = [(i, fn) for i, fn in enumerate(kotlin['functions'])
                            if fn['path'] == 'Check.kt' and fn['name'] == method]
            if (len(declarations) != 1 or declarations[0][1].get('partial_file')
                    or not declarations[0][1].get('jvm_static')
                    or declarations[0][1].get('jvm_owner') != 'io/github/tinmachine/eidolon/NativeBridge'):
                raise SystemExit(f'K2 bridge syntax mismatch: {inherited=} {method=} '
                                 f'declarations={len(declarations)}')
        destroy_sites = [c for c in kotlin['calls'] if c['spelling'] == 'nativeDestroy'
                         and kotlin['functions'][c['caller']]['path'] == 'Check.kt']
        destroys = [c['offset'] for c in destroy_sites if c['resolution'] == 'k2_ir_reference']
        proofs = [e['start'] for e in kotlin['ir_events']
                  if e['kind'] == 'local_argument' and e['path'] == 'Check.kt']
        intervening_expressions = {
            'enumReentry': 'Gate.ENTRY',
            'staticReadReentry': 'FieldGate.value',
            'staticWriteReentry': 'FieldGate.value = 1',
            'templateReentry': '"value=$p"',
        }
        # The captured call and the final suspend caller must both lack a
        # direct-local proof. Every other destroy retains its original evidence.
        if (len(destroys) != 16 + len(intervening_expressions)
                or proofs != [destroys[0], *destroys[2:-1]]):
            gaps = [(kotlin['functions'][c['caller']]['name'], c['offset'],
                     c.get('reference_unknown', c['resolution']))
                    for c in destroy_sites if c['resolution'] != 'k2_ir_reference']
            raise SystemExit(f'K2 direct/captured handle evidence mismatch: {inherited=} '
                             f'{destroys=} {proofs=} {gaps=}')
        # Check the named controls independently of their order in the file.
        for name, expected in (('directHandle', True), ('capturedHandle', False),
                               ('bridgeReentry', True), ('indirectReentry', True),
                               ('aliasReentry', True), ('quietSuspendHandle', False)):
            sites = [c for c in destroy_sites if kotlin['functions'][c['caller']]['name'] == name]
            if (len(sites) != 1 or sites[0]['resolution'] != 'k2_ir_reference'
                    or proofs.count(sites[0]['offset']) != int(expected)):
                raise SystemExit(f'K2 caller-local evidence mismatch: {inherited=} {name=}')
        flow = graph['jni_handle_flow']
        if inherited or implements_boot:
            if flow['candidates']:
                raise SystemExit('K2 opaque base permitted a handle join')
            # Delegation arguments are observed; superinterface bodies are not.
            indirect = (('indirectReentry', 'initializer_reentry', 'incomplete_control')
                        if inherited else
                        ('indirectReentry', 'initializer_unresolved', 'initializer_unresolved'))
            for name, detail, reason in (
                    indirect,
                    ('directHandle', 'initializer_unresolved', 'initializer_unresolved')):
                caller = next(i for i, fn in enumerate(kotlin['functions']) if fn['name'] == name)
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                transfers = [r['call_offset'] for r in graph['jni_flow_candidates']
                             if r['caller'] == caller]
                summary = graph['kotlin_flow']['by_kotlin_index'][str(caller)]
                if ([(c['spelling'], c['resolution']) for c in sites] != [
                        ('nativeCreate', 'k2_ir_reference'), ('nativeDestroy', 'k2_ir_reference')]
                        or transfers != [c['offset'] for c in sites]
                        or not summary.get('incomplete_control')
                        or [sites[0]['argument_offsets'][0], detail]
                        not in summary.get('initializer_boundaries', [])
                        or dict(caller=caller, reason=reason) not in flow['unresolved']):
                    raise SystemExit(f'K2 inherited initialization boundary mismatch: '
                                     f'{inherited=} {implements_boot=} {name=}')
            return
        suspend_caller = next(i for i, fn in enumerate(kotlin['functions'])
                              if fn['name'] == 'quietSuspendHandle')
        suspend_sites = [c for c in kotlin['calls'] if c['caller'] == suspend_caller]
        suspend_summary = graph['kotlin_flow']['by_kotlin_index'][str(suspend_caller)]
        suspend_transfers = [kotlin['functions'][r['kotlin']]['name']
                             for r in graph['jni_flow_candidates'] if r['caller'] == suspend_caller]
        if ([(c['spelling'], c['resolution'], c.get('suspend')) for c in suspend_sites] != [
                ('nativeCreate', 'k2_ir_reference', False),
                ('nativeDestroy', 'k2_ir_reference', False)]
                or suspend_sites[1]['offset'] != destroys[-1]
                or suspend_transfers != ['nativeCreate', 'nativeDestroy']
                or any(kind == 'suspend' for kind, _ in suspend_summary['exits'])
                or suspend_summary.get('direct_arguments')
                or any(r['caller'] == suspend_caller for r in flow['candidates'])
                or not any(r.get('caller') == suspend_caller and r.get('reason')
                           for r in flow['unresolved'])):
            raise SystemExit('K2 suspend caller without suspend calls was not isolated')
        for name, detail in (('opaqueInitProbe', 'initializer_unresolved'),
                             ('longInitProbe', 'initializer_search_limit')):
            caller = next(i for i, fn in enumerate(kotlin['functions']) if fn['name'] == name)
            summary = graph['kotlin_flow']['by_kotlin_index'][str(caller)]
            if (not summary.get('incomplete_control')
                    or [reason for _, reason in summary.get('initializer_boundaries', [])] != [detail]):
                raise SystemExit('K2 initializer search gap missing: ' + name)
        for name, reason in (('positionlessReturn', 'incomplete_control'),
                             ('positionlessThrow', 'incomplete_control'),
                             ('positionlessConstructor', 'unmatched_ir_call'),
                             ('positionedConstructor', 'unmatched_ir_call'),
                             ('emptySpanConstructor', 'unmatched_ir_call'),
                             ('nestedSpanConstructor', 'unmatched_ir_call'),
                             ('objectReentry', 'incomplete_control'),
                             ('bridgeReentry', 'incomplete_control'),
                             ('indirectReentry', 'incomplete_control'),
                             ('aliasReentry', 'incomplete_control'),
                             ('fileReentry', 'incomplete_control'),
                             ('cycleReentry', 'incomplete_control'),
                             *((name, 'incomplete_control') for name in intervening_expressions),
                             ('misplacedThrow', 'incomplete_control')):
            caller = next(i for i, fn in enumerate(kotlin['functions']) if fn['name'] == name)
            summary = graph['kotlin_flow']['by_kotlin_index'][str(caller)]
            transfers = [kotlin['functions'][r['kotlin']]['name']
                         for r in graph['jni_flow_candidates'] if r['caller'] == caller]
            gap = ('kotlin_exception_flow_not_resolved'
                   if name in ('positionlessThrow', 'misplacedThrow') else reason)
            if (transfers != ['nativeCreate', 'nativeDestroy']
                    or not summary.get(reason)
                    or dict(caller=caller, reason=gap) not in flow['unresolved']
                    or any(r['caller'] == caller for r in flow['candidates'])):
                raise SystemExit('K2 unsupported boundary was not isolated: ' + name)
            if name in ('positionlessThrow', 'misplacedThrow'):
                fn = kotlin['functions'][caller]
                throws = [pos for kind, pos in summary['exits'] if kind == 'throw']
                if (len(throws) != 1 or not fn['start'] <= throws[0] <= fn['offset']
                        or not any(e['kind'] == 'throw' and e['path'] == fn['path']
                                   and e['owner_span'] == [throws[0], fn['end']]
                                   and e['start'] == throws[0] and e['end'] == fn['end']
                                   for e in kotlin['ir_events'] if 'owner_span' in e)):
                    raise SystemExit('K2 throw lost its executing function anchor: ' + name)
            if name == 'aliasReentry':
                # Both receivers must be reads of the same parameter, not
                # singleton accesses accidentally covered by the old check.
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                receivers = [c['argument_offsets'][0] for c in sites]
                reads = [(src, dst) for kind, src, dst in summary['data']
                         if kind == 'read' and dst in receivers]
                if ([(c['spelling'], c['resolution']) for c in sites] != [
                        ('nativeCreate', 'k2_ir_reference'), ('nativeDestroy', 'k2_ir_reference')]
                        or [dst for _, dst in reads] != receivers
                        or len({src for src, _ in reads}) != 1
                        or summary.get('initializer_boundaries') != [
                            [c['offset'], 'initializer_reentry'] for c in sites]
                        or any(r['caller'] == caller for r in flow['candidates'])):
                    raise SystemExit('K2 parameter receiver lost initializer reentry evidence')
            if name in ('bridgeReentry', 'indirectReentry', 'fileReentry', 'cycleReentry'):
                # Direct, helper, file-initializer and cyclic paths must identify this caller,
                # not fall back to a blanket veto of the entire receiver.
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                if len(sites) != 2 or not any(
                        e['kind'] == reason and 'owner_span' in e
                        and e.get('initializer_reason') == 'initializer_reentry'
                        and e['owner_span'] == sites[0].get('owner_span') == sites[1].get('owner_span')
                        and e['start'] == sites[0]['argument_offsets'][0]
                        and e['start'] < e['end'] <= sites[0]['ir_end']
                        for e in kotlin['ir_events']):
                    raise SystemExit('K2 dispatch receiver lost initializer reentry: ' + name)
            if name in intervening_expressions:
                # The expression itself must veto the join, not a lost JNI call,
                # an unrelated initializer, or a boundary in another function.
                fn = kotlin['functions'][caller]
                expression = intervening_expressions[name]
                start = KOTLIN.index(expression, fn['start'], fn['end'])
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                if len(sites) != 2 or not any(
                        e['kind'] == reason and e['path'] == fn['path'] and 'owner_span' in e
                        and e['owner_span'] == sites[0].get('owner_span') == sites[1].get('owner_span')
                        and sites[0]['ir_end'] <= start <= e['start'] < e['end']
                        <= start + len(expression) <= sites[1]['offset']
                        for e in kotlin['ir_events']):
                    raise SystemExit('K2 expression boundary missing or misattributed: ' + name)
            if name == 'objectReentry':
                # Only the two JNI calls have syntax sites. The intervening
                # singleton access must itself supply the reentry boundary.
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                if len(sites) != 2 or not any(
                        e['kind'] == reason and 'owner_span' in e
                        and e['owner_span'] == sites[0].get('owner_span') == sites[1].get('owner_span')
                        and sites[0]['ir_end'] <= e['start'] < e['end'] <= sites[1]['offset']
                        and KOTLIN[e['start']:e['end']] == 'ReenterOnAccess'
                        for e in kotlin['ir_events']):
                    raise SystemExit('K2 singleton initialization boundary missing or misattributed')
            if name in ('positionlessConstructor', 'emptySpanConstructor', 'misplacedThrow'):
                fn = kotlin['functions'][caller]
                sites = [c for c in kotlin['calls'] if c['caller'] == caller]
                if len(sites) != 2 or not any(
                        e['kind'] == reason and e['path'] == fn['path']
                        and fn['start'] <= e['start'] <= fn['offset']
                        and e['end'] == fn['end'] for e in kotlin['ir_events']):
                    raise SystemExit('K2 boundary lost its caller anchor: ' + name)
        outer = next(fn for fn in kotlin['functions'] if fn['name'] == 'nestedSpanConstructor')
        marker_index, marker = next((i, fn) for i, fn in enumerate(kotlin['functions'])
                                    if fn['name'] == 'localMarker')
        marker_summary = graph['kotlin_flow']['by_kotlin_index'].get(str(marker_index), {})
        if (marker_summary.get('unmatched_ir_call') or not any(
                e['kind'] == 'unmatched_ir_call' and e['path'] == outer['path']
                and marker['start'] <= e['start'] <= marker['offset'] and e['end'] == marker['end']
                and 'owner_span' in e and outer['start'] <= e['owner_span'][0] <= outer['offset']
                and e['owner_span'][1] == outer['end'] for e in kotlin['ir_events'])):
            raise SystemExit('K2 nested boundary lost or misattributed its actual IR owner')
        boundary_cases = {
            'safeCastHandle': [],
            'checkedCastHandle': ['incomplete_control'],
            'implicitNotNullHandle': ['incomplete_control'],
            'finallyHandle': ['kotlin_exception_flow_not_resolved'],
            'resumedHandle': ['kotlin_resume_flow_not_collected'],
            'positionlessSuspendHandle': ['kotlin_resume_flow_not_collected'],
            'finallyAfterSuspend': ['kotlin_resume_flow_not_collected',
                                    'kotlin_exception_flow_not_resolved'],
        }
        for name, expected_gaps in boundary_cases.items():
            caller, fn = next((i, fn) for i, fn in enumerate(kotlin['functions'])
                              if fn['path'] == 'Flow.kt' and fn['name'] == name)
            sites = [c for c in kotlin['calls'] if c['caller'] == caller
                     and c['spelling'] in ('nativeCreate', 'nativeDestroy')]
            rows = [r for r in graph['jni_flow_candidates'] if r['caller'] == caller]
            if ([(c['spelling'], c['resolution']) for c in sites] != [
                    ('nativeCreate', 'k2_ir_reference'), ('nativeDestroy', 'k2_ir_reference')]
                    or [r['call_offset'] for r in rows] != [c['offset'] for c in sites]):
                raise SystemExit('K2 boundary fixture lost a direct JNI transfer: ' + name)
            joined = [r for r in flow['candidates'] if r['caller'] == caller]
            gaps = [r['reason'] for r in flow['unresolved'] if r.get('caller') == caller]
            if len(joined) != int(not expected_gaps) or gaps != expected_gaps:
                raise SystemExit(f'K2 handle boundary mismatch: {name=} {gaps=}')
            summary = graph['kotlin_flow']['by_kotlin_index'][str(caller)]
            if name in ('safeCastHandle', 'checkedCastHandle'):
                # The checked cast must contribute its own boundary between
                # the two calls; a lost or unrelated observation cannot pass.
                boundaries = [e for e in kotlin['ir_events']
                              if e['path'] == 'Flow.kt' and e['kind'] == 'incomplete_control'
                              and e.get('owner_span') == sites[0]['owner_span']
                              and sites[0]['ir_end'] <= e['start'] < e['end'] <= sites[1]['offset']]
                if name == 'checkedCastHandle':
                    if not any(HANDLE_BOUNDARIES[e['start']:e['end']] == 'value as String'
                               for e in boundaries):
                        raise SystemExit('K2 checked cast has no exception boundary')
                elif boundaries or set(joined[0]['mir']['paths']) != {'normal', 'unwind'}:
                    raise SystemExit('K2 safe cast changed the direct MIR join')
            if name == 'implicitNotNullHandle':
                # The injected operator must be the boundary, not a lost
                # reference, an unrelated check, or a synthetic unmatched call.
                definitions = [dst for kind, _, dst in summary['data'] if kind == 'define']
                ends = [e['end'] for e in kotlin['ir_events']
                        if e['kind'] == 'define' and e['path'] == fn['path']
                        and e['start'] in definitions]
                if (len(ends) != 1 or summary.get('unmatched_ir_call')
                        or not sites[0]['ir_end'] <= ends[0] < sites[1]['offset']
                        or not any(e['kind'] == 'incomplete_control' and e['path'] == fn['path']
                                   and e.get('owner_span') == sites[0]['owner_span'] == sites[1]['owner_span']
                                   and e['start'] == ends[0] and e['end'] == ends[0] + 1
                                   for e in kotlin['ir_events'])):
                    raise SystemExit('K2 implicit null check has no exception boundary')
            if name in ('finallyHandle', 'finallyAfterSuspend'):
                if not any(kind == 'finally' for kind, _, _ in summary['control']):
                    raise SystemExit('K2 finally fixture lacks finally evidence: ' + name)
                if name == 'finallyHandle' and not any(kind == 'throw' for kind, _ in summary['exits']):
                    raise SystemExit('K2 finally fixture lacks throw evidence')
            if name in ('resumedHandle', 'positionlessSuspendHandle', 'finallyAfterSuspend'):
                offsets = [pos for kind, pos in summary['exits'] if kind == 'suspend']
                if name != 'positionlessSuspendHandle':
                    expression = ('pauseFixture()' if name == 'resumedHandle'
                                  else 'resumeFixture(schedule)')
                    pause = HANDLE_BOUNDARIES.index(expression, fn['start'], fn['end'])
                    if offsets != [pause] or not sites[0]['ir_end'] <= pause < sites[1]['offset']:
                        raise SystemExit('K2 positioned suspension not observed between JNI calls: ' + name)
                    if name == 'finallyAfterSuspend' and not any(
                            kind == 'finally' and body <= pause < cleanup <= sites[1]['offset']
                            for kind, body, cleanup in summary['control']):
                        raise SystemExit('K2 finally does not bracket the suspension and destroy')
                elif (len(offsets) != 1 or not fn['start'] <= offsets[0] <= fn['offset']
                      or not summary.get('unmatched_ir_call')):
                    raise SystemExit('K2 positionless suspension lost its caller anchor')
        candidates = [r for r in flow['candidates'] if r['path'] != 'Flow.kt']
        if len(candidates) != 1 or candidates[0]['destroy_call_offset'] != destroys[0]:
            raise SystemExit('ABI handle join mismatch: ' + repr(flow['unresolved']))
        row = candidates[0]
        paths = row['mir']['paths']
        if (kotlin['functions'][row['caller']]['name'] != 'directHandle'
                or paths['normal']['exit'] != 'return'
                or paths['unwind']['exit'] != 'terminate(abi)'
                or paths['normal'].get('drop_unwind_target') != paths['unwind']['blocks'][-1]
                or paths['normal']['drop_line'] == paths['unwind']['drop_line']
                or paths['unwind']['unwind_from_line'] is None):
            raise SystemExit('ABI handle exit mismatch: ' + repr(paths))
        lines = (root / 'model.mir').read_text().splitlines()
        for route in ('normal', 'unwind'):
            drop = lines[paths[route]['drop_line'] - 1].strip()
            if not drop.startswith('drop(' + row['mir']['carrier'] + ') ->'):
                raise SystemExit('ABI handle drop evidence mismatch: ' + route)
        if lines[paths['unwind']['exit_line'] - 1].strip() != 'terminate(abi);':
            raise SystemExit('ABI termination evidence mismatch')


if __name__ == '__main__':
    check()
    check(inherited=True)
    check(implements_boot=True)
