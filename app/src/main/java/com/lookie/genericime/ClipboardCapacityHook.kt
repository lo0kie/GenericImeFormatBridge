package com.lookie.genericime

import android.content.Context
import android.os.Bundle
import android.widget.TextView
import com.lookie.genericime.core.GenericLog
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.regex.Pattern

/**
 * Injects a switch into the host clipboard settings page. When enabled, the automatic
 * trimming path (`ClipboardManager.deleteClipboardDataList`) is suppressed so clipboard
 * history can grow up to 999999 entries; explicit deletions remain untouched.
 */
internal object ClipboardCapacityHook {
    private const val FIELD = "clipboardCapacity"
    private const val KEY = "genericime_clipboard_max_999999"
    private const val PREFS = "com.oplus.keyboard_preferences"
    private const val MAX = 999999
    private const val HOST_MAX = 500
    private val COUNT_PATTERN = Pattern.compile("^(\\d+)/$HOST_MAX$")
    private const val AUTO_PRUNE_CONTINUATION =
        "com.oplus.keyboard.input.function.ClipboardManager\$deleteClipboardDataList\$1"

    fun isEnabled(context: Context?): Boolean = context?.runCatching {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }?.getOrNull() ?: false

    private fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
    }

    fun install(loader: ClassLoader) {
        val fragmentClass = Class.forName("com.oplus.keyboard.settings.ClipBoardSettingFragment", false, loader)
        val onCreatePreferences = fragmentClass.getDeclaredMethod(
            "onCreatePreferences", Bundle::class.java, String::class.java,
        )
        YukiHookBridge.classicHook(onCreatePreferences) {
            after {
                runCatching { inject(instance, loader) }
                    .onFailure { GenericLog.e("$FIELD: inject failed", it) }
            }
        }

        val managerClass = Class.forName("com.oplus.keyboard.input.function.l", false, loader)
        val deleteListMethod = managerClass.declaredMethods.firstOrNull { method ->
            method.name == "h" && method.parameterTypes.size == 2 &&
                method.parameterTypes[1].name == "kotlin.coroutines.jvm.internal.ContinuationImpl"
        }
        if (deleteListMethod != null) {
            YukiHookBridge.hook(deleteListMethod) { chain ->
                val continuation = chain.args.getOrNull(1)
                val active = continuation?.javaClass?.name == AUTO_PRUNE_CONTINUATION
                if (active && isEnabled(currentContext())) {
                    GenericLog.i("$FIELD: skip auto prune (limit=$MAX)")
                    Unit
                } else {
                    chain.proceed()
                }
            }
        } else {
            GenericLog.e("$FIELD: auto prune method not found")
        }

        val setTextMethod = TextView::class.java.getMethod("setText", CharSequence::class.java)
        YukiHookBridge.classicHook(setTextMethod) {
            before {
                val text = args.getOrNull(0) as? CharSequence ?: return@before
                // Hot path: TextView#setText runs for every keyboard/candidate label update.
                // Cheap character checks reject almost everything before touching the regex.
                val length = text.length
                if (length < 5) return@before
                if (text[0] < '0' || text[0] > '9') return@before
                if (text[length - 4] != '/' || text[length - 3] != '5' ||
                    text[length - 2] != '0' || text[length - 1] != '0'
                ) {
                    return@before
                }
                val matcher = COUNT_PATTERN.matcher(text)
                if (!matcher.matches()) return@before
                val view = instance as? TextView ?: return@before
                if (!isEnabled(view.context)) return@before
                val updated = "${matcher.group(1)}/$MAX"
                GenericLog.i("$FIELD: count '$text' -> '$updated'")
                arg(0).set(updated)
            }
        }
        GenericLog.i("$FIELD: installed")
    }

    private val currentApplicationMethod: Method? by lazy {
        runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun currentContext(): Context? = runCatching {
        currentApplicationMethod?.invoke(null) as? Context
    }.getOrNull()

    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        val methods = target.javaClass.methods.filter { it.name == name && it.parameterTypes.size == args.size }
        val method = methods.first { m ->
            args.zip(m.parameterTypes).all { (arg, param) ->
                arg == null || param.isAssignableFrom(arg.javaClass) || boxed(param) == arg.javaClass
            }
        }
        return method.invoke(target, *args)
    }

    private fun boxed(primitive: Class<*>): Class<*> = when (primitive) {
        java.lang.Boolean.TYPE -> Boolean::class.javaObjectType
        java.lang.Integer.TYPE -> Int::class.javaObjectType
        java.lang.Long.TYPE -> Long::class.javaObjectType
        java.lang.Float.TYPE -> Float::class.javaObjectType
        java.lang.Double.TYPE -> Double::class.javaObjectType
        else -> primitive
    }

    private fun inject(fragment: Any, loader: ClassLoader) {
        val context = call(fragment, "getContext") as? Context ?: return
        val anchor = call(fragment, "findPreference", "key_clip_open") ?: return
        val parent = call(anchor, "getParent") ?: return
        val existing = call(fragment, "findPreference", KEY)

        val switchClass = Class.forName("com.coui.appcompat.preference.COUISwitchPreference", false, loader)
        val preference = existing ?: switchClass.getConstructor(Context::class.java).newInstance(context).also {
            call(it, "setKey", KEY)
            call(it, "setPersistent", false)
            call(it, "setOrder", Int.MAX_VALUE - 2)
            call(parent, "addPreference", it)
        }
        call(preference, "setTitle", "扩展剪贴板容量")
        call(preference, "setSummary", "开启后最多保存 $MAX 条")
        call(preference, "setChecked", isEnabled(context))
        val listenerClass = preference.javaClass.methods.first { method ->
            method.name == "setOnPreferenceChangeListener" && method.parameterTypes.size == 1
        }.parameterTypes[0]
        val listener = Proxy.newProxyInstance(
            listenerClass.classLoader,
            arrayOf(listenerClass),
            InvocationHandler { _: Any, method: Method, args: Array<Any?> ->
                if (method.parameterTypes.size == 2 && method.returnType == java.lang.Boolean.TYPE) {
                    val enabled = args.getOrNull(1) as? Boolean
                    if (enabled != null) {
                        setEnabled(context, enabled)
                        GenericLog.i("$FIELD: switch enabled=$enabled")
                    }
                    true
                } else {
                    null
                }
            },
        )
        call(preference, "setOnPreferenceChangeListener", listener)
        GenericLog.i("$FIELD: switch ready key=$KEY enabled=${isEnabled(context)}")
    }

    fun dispose() = Unit
}
