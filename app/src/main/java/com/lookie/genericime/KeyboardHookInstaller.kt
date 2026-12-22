package com.lookie.genericime

import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.core.GenericImeRuntime
import com.lookie.genericime.core.ZWildcardController
import com.lookie.genericime.schema.KeyboardImportReceiver
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal object KeyboardHookInstaller {
    private val installed = AtomicBoolean(false)

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return

        runCatching { KeyboardImportReceiver.register(module) }
            .onFailure { GenericLog.e("register runtime receiver failed", it) }

        val hook = TargetRuntime.current.engine
        val engine = Class.forName(hook.engineClass, false, loader)
        val startUps = engine.declaredMethods.filter { method ->
            method.name == hook.startUpMethod &&
                method.parameterTypes.size in hook.startUpMinArgs..hook.startUpMaxArgs &&
                (!hook.stringOnlyArgs || method.parameterTypes.all { it == String::class.java })
        }
        if (startUps.isEmpty()) {
            GenericLog.e("${hook.engineClass}#${hook.startUpMethod} not found")
            return
        }

        for (method in startUps) {
            val overload = method.parameterTypes.size
            GenericLog.i("found ${hook.engineClass}#${hook.startUpMethod}(${method.parameterTypes.joinToString { it.simpleName }})")
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val curInputType = if (overload > hook.startUpMinArgs) {
                        runCatching {
                            chain.args.getOrNull(hook.inputTypeArgIndex)?.toString()
                        }.getOrDefault(null)
                    } else {
                        null
                    }
                    val before = runCatching {
                        runCatching { KeyboardImportReceiver.register(module) }
                            .onFailure { GenericLog.e("register runtime receiver failed", it) }
                        val consumed = GenericImeRuntime.consumePending(module)
                        val staged = GenericImeRuntime.stageIfPresent()
                        "consumePending=$consumed stage=$staged"
                    }.onFailure {
                        GenericLog.e("before startUp failed overload=$overload curInputType=$curInputType", it)
                    }.getOrDefault("stage=ERROR")
                    GenericLog.i("before startUp overload=$overload curInputType=$curInputType $before")

                    val result = chain.proceed()

                    val after = runCatching {
                        GenericImeRuntime.prepare(module)
                        val built = GenericImeRuntime.buildIfNeeded()
                        val staged = GenericImeRuntime.stageIfPresent()
                        val zWildcard = ZWildcardController.applyStored()
                        "build=$built stage=$staged zWildcard=$zWildcard"
                    }.onFailure {
                        GenericLog.e("after startUp failed overload=$overload curInputType=$curInputType", it)
                    }.getOrDefault("build=ERROR stage=ERROR")
                    GenericLog.i("after startUp overload=$overload curInputType=$curInputType $after")
                    result
                }
        }
        GenericLog.i("hook installed count=${startUps.size}")
    }
}
