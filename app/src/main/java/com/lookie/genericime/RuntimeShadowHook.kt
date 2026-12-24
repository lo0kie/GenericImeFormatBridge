package com.lookie.genericime

import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.core.RuntimeShadow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Redirects Kernel.getEngineDataDir() to RuntimeShadow while a custom dictionary is active.
 * Original files/resources/wb*.bin stay OEM-owned and untouched.
 */
internal object RuntimeShadowHook {
    private const val FIELD = "runtimeShadow"
    private val loggedRedirect = AtomicBoolean(false)

    fun install(loader: ClassLoader) {
        val kernel = Class.forName("com.oplus.keyboard.kernel.Kernel", false, loader)
        val getter = generateSequence(kernel) { it.superclass }
            .flatMap { it.declaredMethods.asSequence() }
            .firstOrNull { method ->
                method.name == "getEngineDataDir" &&
                    method.parameterTypes.isEmpty() &&
                    File::class.java.isAssignableFrom(method.returnType)
            } ?: run {
            GenericLog.e("$FIELD: Kernel#getEngineDataDir() not found")
            return
        }
        YukiHookBridge.hook(getter) { chain ->
            val original = chain.proceed() as? File
            val redirected = original?.let(RuntimeShadow::redirect)
            if (original != null && redirected != null && redirected !== original) {
                if (loggedRedirect.compareAndSet(false, true)) {
                    GenericLog.i("$FIELD: redirect ${original.absolutePath} -> ${redirected.absolutePath}")
                }
            }
            redirected ?: original
        }
        RuntimeShadow.markHookInstalled()
        GenericLog.i("$FIELD: installed Kernel#getEngineDataDir hook")
    }
}
