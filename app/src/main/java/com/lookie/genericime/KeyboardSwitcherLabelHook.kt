package com.lookie.genericime

import android.content.Context
import android.util.Log
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.schema.SchemeRegistryStore
import java.lang.reflect.Method

/**
 * In the keyboard switcher ("键盘选择"), OPlus labels the Wubi subtype via
 * `com.oplus.keyboard.base.util.c#y(Context, KeyboardType)` as "86五笔" / "98五笔" /
 * "新世纪五笔". When a custom Wubi scheme is active, display its name instead —
 * only for the subtype currently selected by `key_wubi_choose`, so other built-in
 * Wubi entries keep their own names.
 *
 * Uses classic hooks instead of chain hooks: YukiHook's chain hooker returns the
 * downstream `proceed()` outcome when `proceed` was called, so a return-value
 * rewrite after `proceed()` would be discarded.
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
    private fun activeChoice(context: Context?): String {
        val chosen = context?.runCatching {
            getSharedPreferences("com.oplus.keyboard_preferences", Context.MODE_PRIVATE)
                .getString("key_wubi_choose", "wubi86")
        }?.getOrNull() ?: return "wubi86"
        return when (chosen) {
            "wubi98" -> "wubi98"
            "wubi06" -> "wubi06"
            else -> "wubi86"
        }
    }

    private fun expectedTypes(choice: String): Set<String> = when (choice) {
        "wubi98" -> setOf("QWERTY_WUBI_98")
        "wubi06" -> setOf("QWERTY_WUBI_NEW")
        else -> setOf("QWERTY_WUBI", "QWERTY_WUBI_86")
    }

    fun install(loader: ClassLoader) {
        val keyboardTypeClass = Class.forName("com.oplus.keyboard.base.enums.KeyboardType", false, loader)
        val utilClass = Class.forName("com.oplus.keyboard.base.util.c", false, loader)
        val candidates = listOf(TargetRuntime.current.keyboardNameMethod, "E", "y").distinct()
        val labelMethod: Method? = candidates.mapNotNull { name ->
            runCatching {
                utilClass.getDeclaredMethod(name, Context::class.java, keyboardTypeClass)
                    .takeIf { it.returnType == String::class.java }
            }.getOrNull()
        }.firstOrNull()
        if (labelMethod == null) {
            Log.e(TAG, "$FIELD: toKeyboardName not found candidates=${candidates.joinToString()}")
            return
        }

        YukiHookBridge.classicHook(labelMethod) {
            after {
                val typeName = (args.getOrNull(1) as? Enum<*>)?.name.orEmpty()
                if (typeName !in WUBI_TYPES) return@after
                val choice = activeChoice(args.getOrNull(0) as? Context)
                val isActiveSubtype = typeName in expectedTypes(choice)
                val active = if (isActiveSubtype) {
                    runCatching { SchemeRegistryStore.active() }.getOrNull()
                } else {
                    null
                }
                val original = result?.toString().orEmpty()
                GenericLog.d("$FIELD: toKeyboardName type=$typeName choice=$choice original='$original' active=${active?.name}")
                if (active != null && active.name.isNotBlank()) {
                    result = active.name
                    GenericLog.i("$FIELD: label type=$typeName original='$original' -> '${active.name}'")
                }
            }
        }
        GenericLog.i("$FIELD: installed method=${labelMethod.name}")
    }

    fun dispose() = Unit
}
