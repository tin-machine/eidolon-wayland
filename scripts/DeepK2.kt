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
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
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
        // Compare IR declarations, not names. Do not attribute deferred method
        // or lambda bodies to the initialization of their containing object.
        val initializerCalls = mutableMapOf<IrClass, Set<IrFunction>>()
        fun reenters(receiver: IrClass, caller: IrFunction?): Boolean {
            if (caller == null || files[receiver.fileOrNull] == null) return false
            val targets = initializerCalls.getOrPut(receiver) {
                val direct = mutableSetOf<IrFunction>()
                val collect = object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        if (element is IrFunction || element is IrClass) return
                        if (element is IrCall && element.symbol.isBound) {
                            direct.add(element.symbol.owner)
                        }
                        element.acceptChildrenVoid(this)
                    }
                }
                for (member in receiver.declarations) {
                    if (member is IrAnonymousInitializer || member is IrField || member is IrProperty) {
                        member.acceptChildrenVoid(collect)
                    }
                }
                direct
            }
            return caller in targets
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
                        // A template can dispatch to user-defined toString without
                        // a separate IrCall in the pre-lowering IR.
                        if (element is IrStringConcatenation &&
                            element.arguments.any { it.type !in simpleStringOperands }) {
                            event("incomplete_control")
                        }
                        // Even a direct dispatch receiver may initialize an object
                        // whose initializer calls this very function.
                        if (element is IrGetObjectValue &&
                            (call == null || call.arguments.firstOrNull() !== element ||
                                call.symbol.owner.parent !== element.symbol.owner ||
                                reenters(element.symbol.owner, function))) {
                            event("incomplete_control")
                        }
                        // Enum entries and static field accesses can initialize a
                        // class and reenter the caller without a syntax call site.
                        // An unbound field cannot establish an instance-only access.
                        if (element is IrGetEnumValue ||
                            (element is IrFieldAccessExpression &&
                                (element.receiver == null || !element.symbol.isBound ||
                                    element.symbol.owner.isStatic))) {
                            event("incomplete_control")
                        }
                        if (inScope || dataEvent) {
                            when (element) {
                                is IrCall -> {
                                    val fn = element.symbol.owner
                                    val dest = files[fn.fileOrNull]
                                    if (fn.isSuspend) event("suspend")
                                    if (dest != null && fn.startOffset >= 0) {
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
                                is IrBranch, is IrLoop, is IrTry, is IrReturn, is IrThrow ->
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
