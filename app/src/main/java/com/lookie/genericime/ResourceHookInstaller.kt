package com.lookie.genericime

import android.content.Context
import android.util.Log
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.compat.ResourceHookProfile
import com.lookie.genericime.core.GenericImeRuntime
import com.lookie.genericime.core.RuntimeShadow
import com.lookie.genericime.schema.SchemaStateStore
import java.io.File
import java.lang.reflect.Method
import kotlin.coroutines.Continuation

internal object ResourceHookInstaller {
    private const val TAG = "GenericIme"
    fun install(loader: ClassLoader) {

        hookResourceRefresh(loader)
        hookKernelRestarts(loader)
        hookVocabularyFiles(loader)
    }

    private fun hookResourceRefresh(loader: ClassLoader) {
        val hook = TargetRuntime.current.resources
        val clazz = hook.resourceUtilClasses.firstNotNullOfOrNull { findClass(it, loader) } ?: return
        val methods = declaredMethods(clazz).filter { method ->
            method.name in hook.resourceRefreshMethods && matchesResourceD(hook, method)
        }
        if (methods.isEmpty()) {
            Log.i(TAG, "${clazz.name}#${hook.resourceRefreshMethods}(Context,boolean,Continuation) not found")
            return
        }
        for (method in methods) {
            val label = "${clazz.name}#${method.name}(${method.parameterTypes.joinToString { it.simpleName }})"
            Log.i(TAG, "found $label")
            hook(method, label) { chain ->
                val result = chain.proceed()
                stage("resource refresh after")
                result
            }
        }
    }

    private fun matchesResourceD(profile: ResourceHookProfile, method: Method): Boolean {
        val types = method.parameterTypes
        var hasContext = false
        var hasBoolean = false
        var hasContinuation = false
        for (type in types) {
            if (!hasContext && (type == Context::class.java || Context::class.java.isAssignableFrom(type))) {
                hasContext = true
            }
            if (!hasBoolean && (type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType)) {
                hasBoolean = true
            }
            if (!hasContinuation && (Continuation::class.java.isAssignableFrom(type) ||
                        type.name == "kotlin.coroutines.jvm.internal.ContinuationImpl")) {
                hasContinuation = true
            }
        }
        return if (profile.resourceRefreshSync) {
            types.size == 2 && hasContext && hasBoolean && method.returnType == java.lang.Boolean.TYPE
        } else {
            types.size == 3 && hasContext && hasBoolean && hasContinuation
        }
    }

    private fun hookKernelRestarts(loader: ClassLoader) {
        val hook = TargetRuntime.current.resources
        val clazz = findClass(hook.kernelClass, loader) ?: return
        val methods = declaredMethods(clazz)
        for (name in hook.kernelRestartMethods) {
            val targets = methods.filter { it.name == name && it.parameterTypes.isEmpty() }
            if (targets.isEmpty()) {
                Log.i(TAG, "${hook.kernelClass}#$name not found")
                continue
            }
            for (method in targets) {
                val label = "${hook.kernelClass}#$name"
                Log.i(TAG, "found $label")
                hook(method, label) { chain ->
                    Log.i(TAG, "$name before")
                    stage("$name before")
                    val result = chain.proceed()
                    Log.i(TAG, "$name after")
                    stage("$name after")
                    result
                }
            }
        }
    }

    private fun hookVocabularyFiles(loader: ClassLoader) {
        val hook = TargetRuntime.current.resources
        val clazz = findClass(hook.vocabularyClass, loader) ?: return
        val methods = declaredMethods(clazz)

        val restore = methods.filter { method ->
            method.name == hook.vocabularyRestoreMethod &&
                method.parameterTypes.size == 2 &&
                method.parameterTypes.all { it == File::class.java }
        }
        if (restore.isEmpty()) {
            Log.i(TAG, "${hook.vocabularyClass}#${hook.vocabularyRestoreMethod}(File,File) not found")
        } else {
            for (method in restore) {
                val label = "${hook.vocabularyClass}#${hook.vocabularyRestoreMethod}(File,File)"
                Log.i(TAG, "found $label")
                hook(method, label) { chain ->
                    val args = safeArgs(chain)
                    logFiles("I before", args)
                    deactivateForHostVocabulary(args)
                    val result = chain.proceed()
                    logFiles("I after", args)
                    if (shouldRestore(args)) stage("I after restore")
                    result
                }
            }
        }

        val delete = methods.filter { method ->
            method.name == hook.vocabularyDeleteMethod &&
                method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == String::class.java
        }
        if (delete.isEmpty()) {
            Log.i(TAG, "${hook.vocabularyClass}#${hook.vocabularyDeleteMethod}(String) not found")
        } else {
            for (method in delete) {
                val label = "${hook.vocabularyClass}#${hook.vocabularyDeleteMethod}(String)"
                Log.i(TAG, "found $label")
                hook(method, label) { chain ->
                    val args = safeArgs(chain)
                    logFiles("K before", args)
                    deactivateForHostVocabulary(args)
                    val result = chain.proceed()
                    logFiles("K after", args)
                    if (shouldRestore(args)) stage("K after restore")
                    result
                }
            }
        }
    }

    private fun hook(
        method: Method,
        label: String,
        body: (YukiChain) -> Any?,
    ) {
        runCatching {
            YukiHookBridge.hook(method) { chain -> body(chain) }
        }.onFailure {
            Log.i(TAG, "hook install failed for $label: ${describe(it)}")
        }
    }

    private fun findClass(name: String, loader: ClassLoader): Class<*>? {
        return runCatching {
            Class.forName(name, false, loader).also { Log.i(TAG, "found class $name") }
        }.getOrElse {
            Log.i(TAG, "class not found: $name (${describe(it)})")
            null
        }
    }

    private fun declaredMethods(clazz: Class<*>): Array<Method> {
        return runCatching { clazz.declaredMethods }.getOrDefault(emptyArray())
    }

    private fun safeArgs(chain: YukiChain): List<Any?> {
        return runCatching { chain.args }.getOrDefault(emptyList())
    }

    private fun stage(where: String) {
        runCatching {
            GenericImeRuntime.stageIfPresent()
        }.onFailure {
            Log.i(TAG, "stageIfPresent failed at $where: ${describe(it)}")
        }
    }

    private fun logFiles(phase: String, args: List<Any?>) {
        args.forEachIndexed { index, value ->
            when (value) {
                is File -> logFile(phase, index, value, value.name)
                is String -> logFile(phase, index, File(value), File(value).name)
                else -> Log.i(TAG, "$phase arg$index=$value")
            }
        }
    }

    private fun logFile(phase: String, index: Int, file: File, name: String) {
        Log.i(
            TAG,
            "$phase arg$index path=${file.absolutePath} name=$name " +
                "exists=${file.exists()} size=${safeSize(file)} lastModified=${safeLastModified(file)}",
        )
    }

    private fun shouldRestore(args: List<Any?>): Boolean {
        if (!hasCustomState()) return false
        val names = TargetRuntime.current.dictionaryNames
        return args.any { value ->
            val name = when (value) {
                is File -> value.name
                is String -> File(value).name
                else -> null
            }
            name in names
        }
    }

    /**
     * Host-side vocabulary restore/delete acts on files/resources/wb*.bin. While our
     * shadow is active the engine would keep reading the custom dictionary, so hand
     * control back to the host before proceeding.
     */
    private fun deactivateForHostVocabulary(args: List<Any?>) {
        if (RuntimeShadow.activeDir() == null) return
        val root = runCatching { File(GenericImeRuntime.RES_FILES).canonicalPath }.getOrNull() ?: return
        val names = TargetRuntime.current.dictionaryNames
        val hits = args.mapNotNull { value ->
            val file = when (value) {
                is File -> value
                is String -> File(value)
                else -> null
            }
            if (file == null || file.name !in names) return@mapNotNull null
            val path = runCatching { file.canonicalPath }.getOrNull() ?: return@mapNotNull null
            path.takeIf { it.startsWith(root + File.separator) }
        }
        if (hits.isEmpty()) return
        Log.i(TAG, "host vocabulary operation on ${hits.joinToString()}; deactivating runtime shadow")
        RuntimeShadow.deactivate()
        runCatching { SchemaStateStore.clear() }
            .onFailure { Log.w(TAG, "clear state for host vocabulary failed error=${describe(it)}") }
        runCatching { File(GenericImeRuntime.STAGING).delete() }.let { }
        runCatching { ShortCodePriorityHook.reload() }.let { }
    }

    private fun hasCustomState(): Boolean {
        return runCatching {
            val staged = File(GenericImeRuntime.STAGING)
            staged.exists() && staged.length() >= 16
        }.getOrDefault(false)
    }

    private fun safeSize(file: File): Long {
        return runCatching { if (file.exists()) file.length() else -1L }.getOrDefault(-1L)
    }

    private fun safeLastModified(file: File): Long {
        return runCatching { if (file.exists()) file.lastModified() else -1L }.getOrDefault(-1L)
    }

    private fun describe(throwable: Throwable): String {
        return "${throwable.javaClass.simpleName}: ${throwable.message ?: ""}"
    }

}
