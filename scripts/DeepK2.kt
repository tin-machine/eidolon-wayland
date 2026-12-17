// Optional compiler plugin, Kotlin 2.4.21. Only run in a trusted, isolated build.
@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package deep

import java.io.File
import java.util.Base64
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid

class Registrar : CompilerPluginRegistrar() {
    override val supportsK2 = true
    override val pluginId = "eidolon.deep"
    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        IrGenerationExtension.registerExtension(References())
    }
}

private class References : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val root = File(System.getenv("DEEP_SOURCE_ROOT") ?: ".").canonicalFile
        val files = moduleFragment.files.associateWith { file ->
            val path = File(file.fileEntry.name).canonicalFile
            require(path.startsWith(root))
            path.relativeTo(root).invariantSeparatorsPath
        }
        val simpleStringOperands = with(pluginContext.irBuiltIns) {
            setOf(stringType, booleanType, charType, byteType, shortType, intType,
                longType, floatType, doubleType)
        }
        fun implicitControl(element: IrElement): Boolean = when (element) {
            is IrStringConcatenation -> element.arguments.any { it.type !in simpleStringOperands }
            is IrGetEnumValue -> true
            is IrFieldAccessExpression -> element.receiver == null || !element.symbol.isBound ||
                element.symbol.owner.isStatic
            else -> false
        }
        // One bounded closure per receiver. Compare declarations, not call spellings.
        // A visited declaration is already queued or expanded, including on a cycle.
        val initializerCalls = mutableMapOf<IrClass, Pair<Set<IrFunction>, String?>>()
        val handleMethods = setOf("nativeCreate", "nativeDestroy")
        fun initializerBoundary(receiver: IrClass, caller: IrFunction?): String? {
            if (caller == null || files[receiver.fileOrNull] == null) return null
            val (targets, gap) = initializerCalls.getOrPut(receiver) {
                val reached = mutableSetOf<IrFunction>()
                val pending = ArrayDeque<IrSimpleFunction>()
                var unknown: String? = null
                // JVM default methods can cause superinterface initialization
                // even when the constructor delegates directly to Any.
                var opaqueBase = receiver.superTypes.any {
                    it.classOrNull !== pluginContext.irBuiltIns.anyClass
                }
                val scannedFiles = mutableSetOf<IrFile>()
                val collect = object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        // Deferred bodies are not executed merely by declaring them.
                        if (unknown != null || element is IrFunction || element is IrClass) return
                        if (element is IrDelegatingConstructorCall) {
                            // Evaluate the delegation arguments even when the base
                            // constructor itself is outside this summary profile.
                            if (!element.symbol.isBound ||
                                element.symbol.owner.parent !== pluginContext.irBuiltIns.anyClass.owner) {
                                opaqueBase = true
                            }
                        } else if (element is IrCall) {
                            val target = if (element.symbol.isBound) element.symbol.owner else null
                            when {
                                target == null -> unknown = "initializer_unresolved"
                                // Stop at the two JNI endpoints of this receiver. Their
                                // identities and ABI are checked separately by the join.
                                target.parent === receiver && target.isExternal &&
                                    target.name.asString() in handleMethods -> Unit
                                target in reached -> Unit
                                reached.size >= 32 -> unknown = "initializer_search_limit"
                                target.modality != Modality.FINAL || target.isSuspend ||
                                    target.isExternal || files[target.fileOrNull] == null ->
                                    unknown = "initializer_unresolved"
                                else -> {
                                    reached.add(target)
                                    pending.addLast(target)
                                }
                            }
                        } else if (element is IrConstructorCall || implicitControl(element) ||
                            (element is IrGetObjectValue && (!element.symbol.isBound ||
                                element.symbol.owner !== receiver))) {
                            unknown = "initializer_unresolved"
                        }
                        element.acceptChildrenVoid(this)
                    }
                }
                fun collectInitializers(members: List<IrDeclaration>) {
                    for (member in members) {
                        val initial = when (member) {
                            is IrConstructor -> member.body.also {
                                if (it !is IrBlockBody) opaqueBase = true
                            }
                            is IrAnonymousInitializer -> member.body
                            is IrField -> member.initializer
                            is IrProperty -> member.backingField?.initializer
                            else -> null
                        }
                        initial?.acceptChildrenVoid(collect)
                    }
                }
                collectInitializers(receiver.declarations)
                while (unknown == null && pending.isNotEmpty()) {
                    val target = pending.removeFirst()
                    // A top-level JVM call may initialize its file class before
                    // entering even an empty helper. Share the function budget.
                    val file = target.parent as? IrFile
                    if (file != null && scannedFiles.add(file)) {
                        collectInitializers(file.declarations)
                    }
                    val body = target.body
                    if (body !is IrBlockBody && body !is IrExpressionBody) {
                        unknown = "initializer_unresolved"
                        break
                    }
                    // Include possible default expressions conservatively.
                    for (parameter in target.parameters) {
                        parameter.defaultValue?.acceptChildrenVoid(collect)
                    }
                    body.acceptChildrenVoid(collect)
                }
                // A hard search stop retains its original diagnostic. Otherwise
                // known argument paths remain distinguishable from an opaque base.
                if (unknown != null) {
                    emptySet<IrFunction>() to unknown
                } else {
                    reached to (if (opaqueBase) "initializer_unresolved" else null)
                }
            }
            return if (caller in targets) "initializer_reentry" else gap
        }
        // Encode each field separately. Never serialize source text or constants.
        val encoder = Base64.getEncoder()
        File(System.getenv("DEEP_K2_OUTPUT")).bufferedWriter().use { out ->
            fun emit(vararg fields: Any) {
                out.appendLine(fields.joinToString("\t") {
                    encoder.encodeToString(it.toString().toByteArray())
                })
            }
            for ((file, path) in files) {
                emit("file", path)
                file.acceptChildrenVoid(object : IrVisitorVoid() {
                    // Track the actual IR container, including fields and initializers.
                    private var enclosing: IrDeclaration? = null
                    private var positionedScope: IrDeclaration? = null
                    private var positionedFunction: IrFunction? = null
                    private var parentCall: IrCall? = null

                    override fun visitElement(element: IrElement) {
                        val scope = enclosing
                        val anchor = positionedScope
                        val function = positionedFunction
                        // A nonnegative offset can still be an empty or foreign span.
                        // Never let such a declaration replace the enclosing veto anchor.
                        val inScope = element.startOffset >= 0 && element.startOffset < element.endOffset &&
                            (anchor == null || (anchor.startOffset <= element.startOffset &&
                                element.endOffset <= anchor.endOffset))
                        // Keep existing def-use observations, including synthetic writes.
                        val dataEvent = element is IrSetValue || (element.startOffset >= 0 &&
                            (element is IrGetValue || element is IrVariable))
                        fun event(kind: String, vararg fields: Any) {
                            val site = if (inScope || dataEvent) element else (anchor ?: return)
                            // A synthetic boundary can borrow a nested function's span.
                            // Preserve the actual IR function independently of that site.
                            if (function != null && !dataEvent && kind != "local_argument") {
                                emit(kind, path, site.startOffset, site.endOffset, "@owner",
                                    function.startOffset, function.endOffset, *fields)
                            } else {
                                emit(kind, path, site.startOffset, site.endOffset, *fields)
                            }
                        }
                        val call = parentCall
                        // Templates, enum entries and static fields can execute
                        // user code without a separate IrCall at the access site.
                        // A checked cast or an implicit non-null assertion can
                        // throw without an IrCall. A safe cast yields null instead.
                        if (implicitControl(element) || (element is IrTypeOperatorCall &&
                            (element.operator == IrTypeOperator.CAST ||
                                element.operator == IrTypeOperator.IMPLICIT_NOTNULL))) {
                            event("incomplete_control")
                        }
                        val callee = if (element is IrCall && element.symbol.isBound) {
                            element.symbol.owner
                        } else null
                        // Even a positionless call can suspend. The event helper
                        // keeps the enclosing anchor and the executing IR owner.
                        if (callee?.isSuspend == true) event("suspend")
                        if (element is IrGetObjectValue) {
                            if (call == null || call.arguments.firstOrNull() !== element ||
                                !call.symbol.isBound || !element.symbol.isBound ||
                                call.symbol.owner.parent !== element.symbol.owner) {
                                event("incomplete_control")
                            } else {
                                initializerBoundary(element.symbol.owner, function)?.let {
                                    event("incomplete_control", it)
                                }
                            }
                        }
                        if (inScope || dataEvent) {
                            when (element) {
                                is IrCall -> {
                                    val fn = callee
                                    val dest = files[fn?.fileOrNull]
                                    if (fn != null && dest != null && fn.startOffset >= 0) {
                                        // An object passed through a parameter is an IrGetValue,
                                        // not an IrGetObjectValue. Use the resolved JNI owner
                                        // and anchor the veto at the call in that case.
                                        val receiver = fn.parent as? IrClass
                                        if (receiver?.kind == ClassKind.OBJECT && fn.isExternal &&
                                            fn.name.asString() in handleMethods &&
                                            element.arguments.firstOrNull() !is IrGetObjectValue) {
                                            initializerBoundary(receiver, function)?.let {
                                                event("incomplete_control", it)
                                            }
                                        }
                                        event("call", dest, fn.startOffset, fn.name.asString(),
                                            element.type.render(), fn.isSuspend,
                                            element.arguments.joinToString(",") { (it?.startOffset ?: -1).toString() })
                                        // A shared start offset alone does not prove that an
                                        // argument is the unmodified result of an initializer.
                                        element.arguments.forEachIndexed { index, argument ->
                                            val read = argument as? IrGetValue ?: return@forEachIndexed
                                            val local = read.symbol.owner as? IrVariable ?: return@forEachIndexed
                                            val initial = local.initializer as? IrCall ?: return@forEachIndexed
                                            val owner = scope as? IrSimpleFunction ?: return@forEachIndexed
                                            val body = owner.body as? IrBlockBody ?: return@forEachIndexed
                                            if (owner === anchor && local.parent === owner &&
                                                !local.isVar && !owner.isSuspend &&
                                                owner.fileOrNull == file && body.statements.any { it === local }) {
                                                event("local_argument", index, read.startOffset,
                                                    local.startOffset, initial.startOffset, owner.startOffset)
                                            }
                                        }
                                    } else {
                                        event("unmatched_ir_call")
                                    }
                                }
                                // Constructors may run arbitrary initializers, including recursion.
                                is IrConstructorCall -> event("unmatched_ir_call")
                                is IrGetValue -> event("read", element.symbol.owner.startOffset)
                                is IrSetValue -> event("write", element.symbol.owner.startOffset)
                                is IrTry -> event("try", element.tryResult.startOffset,
                                    element.finallyExpression?.startOffset ?: -1,
                                    element.catches.joinToString(",") { it.result.startOffset.toString() })
                                is IrBranch -> event("branch", element.condition.startOffset, element.result.startOffset)
                                is IrLoop -> event("loop", element.condition.startOffset, element.body?.startOffset ?: -1)
                                is IrVariable -> event("define", element.initializer?.startOffset ?: -1)
                                is IrThrow -> event("throw")
                                is IrReturn -> event("return")
                            }
                        } else if (anchor != null) {
                            // Use the nearest positioned declaration only to veto a join.
                            // A synthetic declaration must not hide a control transfer.
                            when (element) {
                                is IrCall, is IrConstructorCall -> event("unmatched_ir_call")
                                is IrThrow -> {
                                    event("throw")
                                    event("incomplete_control")
                                }
                                is IrBranch, is IrLoop, is IrTry, is IrReturn ->
                                    event("incomplete_control")
                            }
                        }
                        if (element is IrDeclaration) {
                            enclosing = element
                            if (inScope) {
                                positionedScope = element
                                if (element is IrFunction) positionedFunction = element
                            }
                        }
                        parentCall = element as? IrCall
                        element.acceptChildrenVoid(this)
                        parentCall = call
                        enclosing = scope
                        positionedScope = anchor
                        positionedFunction = function
                    }
                })
            }
        }
    }
}
