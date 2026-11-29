package com.noyclic.literdsp

import com.qualcomm.qti.QnnDelegate
import java.lang.reflect.Modifier

internal object QnnProfilerApiSurface {
    private val inspectedClasses = listOf(
        QnnDelegate::class.java.name,
        QnnDelegate.Options::class.java.name,
        "org.tensorflow.lite.Delegate",
        "org.tensorflow.lite.Interpreter\$Options"
    )

    fun capture(): String = buildString {
        val candidates = mutableListOf<String>()
        inspectedClasses.forEach { className ->
            appendLine("api.class=$className")
            val type = runCatching {
                Class.forName(className, false, QnnDelegate::class.java.classLoader)
            }.getOrElse { failure ->
                appendLine("api.classLoadError=$className:\${failure.javaClass.simpleName}:\${failure.message.orEmpty()}")
                return@forEach
            }
            type.declaredConstructors
                .map { constructor ->
                    "api.constructor=\${Modifier.toString(constructor.modifiers)}(" +
                        constructor.parameterTypes.joinToString(",") { it.typeName } + ")"
                }
                .sorted().forEach(::appendLine)
            type.declaredMethods
                .filterNot { it.isSynthetic || it.isBridge }
                .map { method ->
                    val signature = "api.method=\${Modifier.toString(method.modifiers)} " +
                        "\${method.returnType.typeName} \${method.name}(" +
                        method.parameterTypes.joinToString(",") { it.typeName } + ")"
                    if (PROFILE_TERMS.containsMatchIn(signature)) candidates += signature
                    signature
                }
                .sorted().forEach(::appendLine)
            type.declaredFields
                .filterNot { it.isSynthetic }
                .map { field ->
                    val signature = "api.field=\${Modifier.toString(field.modifiers)} " +
                        "\${field.type.typeName} \${field.name}"
                    if (PROFILE_TERMS.containsMatchIn(signature)) candidates += signature
                    signature
                }
                .sorted().forEach(::appendLine)
        }
        appendLine("api.profilingCandidates=\${candidates.size}")
        candidates.sorted().forEach(::appendLine)
    }

    private val PROFILE_TERMS = Regex("profil|nativeHandle|delegate|backend|skel", RegexOption.IGNORE_CASE)
}

internal object NativeQnnSymbolProbe {
    fun inspect(nativeLibraryDir: String): String = try {
        System.loadLibrary("qnn_dsp_probe_native")
        inspectNative(nativeLibraryDir)
    } catch (failure: Throwable) {
        "nativeSymbolProbe=unavailable; \${failure.javaClass.simpleName}: \${failure.message.orEmpty()}"
    }

    @JvmStatic
    private external fun inspectNative(nativeLibraryDir: String): String
}
