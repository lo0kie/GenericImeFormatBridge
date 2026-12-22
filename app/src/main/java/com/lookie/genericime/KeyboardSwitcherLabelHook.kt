package com.lookie.genericime

import android.content.Context
import android.widget.TextView
import android.util.Log
import com.lookie.genericime.schema.SchemeRegistryStore
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In the keyboard switcher ("键盘选择"), OPlus labels the Wubi subtype via
 * `com.oplus.keyboard.base.util.c#y(Context, KeyboardType)` as "86五笔".
 * When a custom Wubi scheme is active, display its name instead.
 */
internal object KeyboardSwitcherLabelHook {
    private const val TAG = "GenericIme"
    private const val FIELD = "keyboardSwitcherLabel"
    private val WUBI_TYPES = setOf(
        "QWERTY_WUBI",
        "QWERTY_WUBI_86",
        "QWERTY_WUBI_98",
        "QWERTY_WUBI_NEW",
    )
    private val installed = AtomicBoolean(false)

    fun install(module: XposedModule, loader: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val keyboardTypeClass = Class.forName("com.oplus.keyboard.base.enums.KeyboardType", false, loader)
        val labelMethod: Method = runCatching {
            Class.forName("com.oplus.keyboard.base.util.c", false, loader)
                .getDeclaredMethod("y", Context::class.java, keyboardTypeClass)
        }.onFailure { Log.e(TAG, "$FIELD: toKeyboardName not found", it) }.getOrNull() ?: return

        module.hook(labelMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val original = chain.proceed() as? String
                val type = chain.args.getOrNull(1)
                val typeName = type?.javaClass?.name?.substringAfterLast('.').orEmpty()
                val isWubi = typeName in WUBI_TYPES
                val active = if (isWubi) {
                    runCatching { SchemeRegistryStore.active() }.getOrNull()
                } else {
                    null
                }
                if (isWubi) {
                    Log.i(TAG, "$FIELD: toKeyboardName type=$typeName original='$original' active=${active?.name}")
                }
                if (active != null && active.name.isNotBlank()) {
                    Log.i(TAG, "$FIELD: '$original' -> '${active.name}' slot=${active.slot}")
                    active.name
                } else {
                    original
                }
            }
        val setTextMethod = TextView::class.java.getMethod("setText", CharSequence::class.java)
        module.hook(setTextMethod)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val text = chain.args.firstOrNull() as? CharSequence
                if (text != null && text.toString() == "86五笔") {
                    val active = runCatching { SchemeRegistryStore.active() }.getOrNull()
                    if (active != null && active.name.isNotBlank()) {
                        val args = chain.args.toTypedArray()
                        args[0] = active.name
                        Log.i(TAG, "$FIELD: TextView '86五笔' -> '${active.name}' slot=${active.slot}")
                        chain.proceed(args)
                    } else {
                        chain.proceed()
                    }
                } else {
                    chain.proceed()
                }
            }
        Log.i(TAG, "$FIELD: installed")
    }
}
