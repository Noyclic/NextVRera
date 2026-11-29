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
                appendLine("api.classLoadError=$className:${failure.javaClass.simpleName}:${failure.message.orEmpty()}")
                return@forEach
            }
            type.declaredConstructors
                .map { constructor ->
                    "api.constructor=${Modifier.toString(constructor.modifiers)}(" +
                        constructor.parameterTypes.joinToString(",") { it.typeName } + ")"
                }
                .sorted().forEach(::appendLine)
            type.declaredMethods
                .filterNot { it.isSynthetic || it.isBridge }
                .map { method ->
                    val signature = "api.method=${Modifier.toString(method.modifiers)} " +
                        "${method.returnType.typeName} ${method.name}(" +
                        method.parameterTypes.joinToString(",") { it.typeName } + ")"
                    if (PROFILE_TERMS.containsMatchIn(signature)) candidates += signature
                    signature
                }
                .sorted().forEach(::appendLine)
            type.declaredFields
                .filterNot { it.isSynthetic }
                .map { field ->
                    val signature = "api.field=${Modifier.toString(field.modifiers)} " +
                        "${field.type.typeName} ${field.name}"
                    if (PROFILE_TERMS.containsMatchIn(signature)) candidates += signature
                    signature
                }
                .sorted().forEach(::appendLine)
        }
        appendLine("api.profilingCandidates=${candidates.size}")
        candidates.sorted().forEach(::appendLine)
    }

    private val PROFILE_TERMS = Regex("profil|nativeHandle|delegate|backend|skel", RegexOption.IGNORE_CASE)
}

internal object NativeQnnSymbolProbe {
    fun inspect(nativeLibraryDir: String): String = try {
        NativeQnnExternalDelegate.inspect(nativeLibraryDir)
    } catch (failure: Throwable) {
        "nativeSymbolProbe=unavailable; ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
    }

    fun hasPerOpProfiler(report: String): Boolean {
        val requiredSymbols = listOf(
            "tflite_plugin_create_delegate",
            "tflite_plugin_destroy_delegate",
            "TfLiteQnnDelegateGetProfilingResult",
            "TfLiteQnnDelegateClearProfilingResult"
        )
        return requiredSymbols.all { symbol ->
            report.contains("native.symbol=libQnnTFLiteDelegate.so:$symbol; exported=true")
        }
    }
}
