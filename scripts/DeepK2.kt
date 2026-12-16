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
                    override fun visitElement(element: IrElement) {
                        if (element.startOffset >= 0) {
                            fun event(kind: String, vararg fields: Any) {
                                emit(kind, path, element.startOffset, element.endOffset, *fields)
                            }
                            when (element) {
                                is IrCall -> {
                                    val fn = element.symbol.owner
                                    val dest = files[fn.fileOrNull]
                                    if (fn.isSuspend) event("suspend")
                                    if (dest != null && fn.startOffset >= 0) {
                                        event("call", dest, fn.startOffset, fn.name.asString(),
                                            element.type.render(), fn.isSuspend,
                                            element.arguments.joinToString(",") { (it?.startOffset ?: -1).toString() })
                                    }
                                }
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
                        }
                        element.acceptChildrenVoid(this)
                    }
                })
            }
        }
    }
}
