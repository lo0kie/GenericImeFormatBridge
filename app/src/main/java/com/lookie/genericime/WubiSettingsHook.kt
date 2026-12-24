package com.lookie.genericime

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.lookie.genericime.compat.SettingsHookProfile
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericLog
import com.lookie.genericime.core.ZWildcardController
import com.lookie.genericime.schema.SchemeEntry
import com.lookie.genericime.schema.SchemaImportCoordinator
import com.lookie.genericime.schema.SchemeRegistry
import com.lookie.genericime.schema.SchemeRegistryStore
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.io.File
import java.util.WeakHashMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal object WubiSettingsHook {
    private const val TAG = "GenericIme"
    private const val FIELD = "wubiSettingsHook"
    private const val IMPORT_KEY = "genericime_import_format"
    private const val IMPORTING_KEY = "genericime_importing_placeholder"
    private const val Z_WILDCARD_KEY = "genericime_z_wildcard"
    private const val SHORT_CODE_PRIORITY_KEY = "genericime_short_code_priority"
    private const val SLOT_KEY_PREFIX = "genericime_format_slot_"
    private const val REQUEST_OPEN_DOCUMENT = 0x47454D31 // "GEM1"
    private const val MAX_SLOTS = 3

    private val importBusy = AtomicBoolean(false)
    @Volatile private var importExecutor = newImportExecutor()
    private data class MethodKey(val clazz: Class<*>, val name: String, val paramTypes: List<Class<*>>)
    private val methodCache = HashMap<MethodKey, Method?>()
    private data class LineCountKey(val path: String, val length: Long, val modified: Long)
    private val lineCountCache = HashMap<LineCountKey, Long>()

    private fun newImportExecutor() = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GenericImeImport").apply { isDaemon = true }
    }
    private fun ensureImportExecutor() {
        if (importExecutor.isShutdown || importExecutor.isTerminated) {
            synchronized(this) {
                if (importExecutor.isShutdown || importExecutor.isTerminated) {
                    importExecutor = newImportExecutor()
                    Log.i(TAG, "$FIELD: importExecutor recreated after hot reload")
                }
            }
        }
    }
    private val states = WeakHashMap<Any, UiState>()
    @Volatile private var pendingImportSlot = 0
    @Volatile private var currentFragment: Any? = null

    private class UiState {
        var pendingImportSlot: Int = 0
        val slotPreferences: Array<Any?> = arrayOfNulls(MAX_SLOTS)
        var parent: Any? = null
    }

    private class Reflection(loader: ClassLoader, profile: SettingsHookProfile) {
        val loader: ClassLoader = loader
        val preferenceClass: Class<*> = Class.forName(profile.preferenceClass, false, loader)
        val preferenceImplClass: Class<*> = runCatching {
            Class.forName(profile.cardPreferenceClass, false, loader)
        }.getOrElse { preferenceClass }
        val markPreferenceClass: Class<*> = runCatching {
            Class.forName("com.coui.appcompat.preference.COUIMarkPreference", false, loader)
        }.getOrElse { preferenceImplClass }
        val preferenceCategoryClass: Class<*> = Class.forName(profile.preferenceCategoryClass, false, loader)
        val preferenceGroupClass: Class<*> = Class.forName(profile.preferenceGroupClass, false, loader)
        val twoStateClass: Class<*> = Class.forName(profile.twoStatePreferenceClass, false, loader)
        val switchPreferenceClass: Class<*> = runCatching {
            Class.forName(profile.switchPreferenceClass, false, loader)
        }.getOrElse { Class.forName(profile.fallbackSwitchPreferenceClass, false, loader) }

        val constructor: java.lang.reflect.Constructor<*> =
            preferenceImplClass.getConstructor(Context::class.java)
        val markConstructor: java.lang.reflect.Constructor<*> = runCatching {
            markPreferenceClass.getConstructor(Context::class.java)
        }.getOrElse { constructor }
        val setJumpDrawable: Method? = runCatching {
            preferenceClass.getMethod("setJump", Drawable::class.java)
        }.getOrNull()
        val setJumpInt: Method? = runCatching {
            preferenceClass.getMethod("setJump", Int::class.javaPrimitiveType)
        }.getOrNull()
        val setWidgetLayoutResource: Method? = runCatching {
            preferenceClass.getMethod("setWidgetLayoutResource", Int::class.javaPrimitiveType)
        }.getOrNull()
        val setOrder: Method? = runCatching {
            preferenceClass.getMethod("setOrder", Int::class.javaPrimitiveType)
        }.getOrNull()
        val setEnabled: Method? = runCatching {
            preferenceClass.getMethod("setEnabled", java.lang.Boolean.TYPE)
        }.getOrNull()
        val setSupportCardUse: Method? = runCatching {
            preferenceImplClass.getMethod("setIsSupportCardUse", java.lang.Boolean.TYPE)
        }.getOrNull()
        val markSupportCardUse: Method? = runCatching {
            markPreferenceClass.getMethod("setIsSupportCardUse", java.lang.Boolean.TYPE)
        }.getOrNull()
        val onBindViewHolder: Method? = preferenceClass.declaredMethods.firstOrNull { method ->
            method.name == "onBindViewHolder" &&
                method.parameterTypes.size == 1 &&
                hasItemViewField(method.parameterTypes[0])
        }
        val couiDialogBuilderClass: Class<*>? = runCatching {
            Class.forName("com.coui.appcompat.dialog.COUIAlertDialogBuilder", false, loader)
        }.getOrNull()
        val couiDialogConstructor = couiDialogBuilderClass?.let { clazz ->
            runCatching { clazz.getConstructor(Context::class.java) }.getOrNull()
        }
        val couiDialogSetTitle = couiDialogBuilderClass?.let { clazz ->
            runCatching { clazz.getMethod("setTitle", CharSequence::class.java) }.getOrNull()
        }
        val couiDialogSetMessage = couiDialogBuilderClass?.let { clazz ->
            runCatching { clazz.getMethod("setMessage", CharSequence::class.java) }.getOrNull()
        }
        val couiDialogSetNeutral = couiDialogBuilderClass?.let { clazz ->
            runCatching {
                clazz.getMethod(
                    "setNeutralButton",
                    CharSequence::class.java,
                    DialogInterface.OnClickListener::class.java,
                )
            }.getOrNull()
        }
        val couiDialogSetNegative = couiDialogBuilderClass?.let { clazz ->
            runCatching {
                clazz.getMethod(
                    "setNegativeButton",
                    CharSequence::class.java,
                    DialogInterface.OnClickListener::class.java,
                )
            }.getOrNull()
        }
        val couiDialogSetBlur = couiDialogBuilderClass?.let { clazz ->
            runCatching {
                clazz.getMethod("setBlurBackgroundDrawable", java.lang.Boolean.TYPE)
            }.getOrNull()
        }
        val couiDialogShow = couiDialogBuilderClass?.let { clazz ->
            runCatching { clazz.getMethod("show") }.getOrNull()
        }
        val switchConstructor: java.lang.reflect.Constructor<*> =
            switchPreferenceClass.getConstructor(Context::class.java)
        val addPreference: Method = singleArgMethod(preferenceGroupClass, "addPreference") {
            it.isAssignableFrom(preferenceClass)
        }
        val removePreference: Method = singleArgMethod(preferenceGroupClass, "removePreference") {
            it.isAssignableFrom(preferenceClass)
        }
        val findPreferenceInGroup: Method? = runCatching {
            singleArgMethod(preferenceGroupClass, "findPreference") {
                it == String::class.java || it.isAssignableFrom(CharSequence::class.java)
            }
        }.getOrNull()
        val setKey: Method = textMethod(preferenceClass, "setKey")
        val setTitle: Method = textMethod(preferenceClass, "setTitle")
        val setSummary: Method = textMethod(preferenceClass, "setSummary")
        val setPersistent: Method = singleArgMethod(preferenceClass, "setPersistent") {
            it == java.lang.Boolean.TYPE
        }
        val setOnPreferenceClickListener: Method = preferenceClass.methods.first { method ->
            method.name == "setOnPreferenceClickListener" && method.parameterTypes.size == 1
        }
        val setOnPreferenceChangeListener: Method = preferenceClass.methods.first { method ->
            method.name == "setOnPreferenceChangeListener" && method.parameterTypes.size == 1
        }
        val listenerClass: Class<*> = setOnPreferenceClickListener.parameterTypes[0]
        val changeListenerClass: Class<*> = setOnPreferenceChangeListener.parameterTypes[0]
        val clickCallback: Method = listenerClass.declaredMethods.first { method ->
            java.lang.reflect.Modifier.isAbstract(method.modifiers) &&
                method.returnType == java.lang.Boolean.TYPE &&
                method.parameterTypes.size == 1
        }
        val changeCallback: Method = changeListenerClass.declaredMethods.first { method ->
            java.lang.reflect.Modifier.isAbstract(method.modifiers) &&
                method.returnType == java.lang.Boolean.TYPE &&
                method.parameterTypes.size == 2
        }
        val setChecked: Method = twoStateClass.getMethod("setChecked", java.lang.Boolean.TYPE)
        val isChecked: Method = twoStateClass.getMethod("isChecked")
        init {
            GenericLog.d(
                "$FIELD: reflection listener=${listenerClass.name}.${clickCallback.name} " +
                    "change=${changeListenerClass.name}.${changeCallback.name} " +
                    "switch=${switchPreferenceClass.name}"
            )
        }

        private fun singleArgMethod(
            clazz: Class<*>,
            name: String,
            predicate: (Class<*>) -> Boolean,
        ): Method = clazz.methods.first { method ->
            method.name == name && method.parameterTypes.size == 1 && predicate(method.parameterTypes[0])
        }

        private fun textMethod(clazz: Class<*>, name: String): Method = singleArgMethod(clazz, name) {
            it == String::class.java || it.isAssignableFrom(CharSequence::class.java)
        }

        private fun hasItemViewField(clazz: Class<*>): Boolean {
            var current: Class<*>? = clazz
            while (current != null) {
                if (current.declaredFields.any { it.name == "itemView" }) return true
                current = current.superclass
            }
            return false
        }
    }

    fun install(loader: ClassLoader) {

        ensureImportExecutor()
        val reflection = runCatching { Reflection(loader, TargetRuntime.current.settings) }
            .onFailure { Log.e(TAG, "$FIELD: androidx.preference reflection failed key=$IMPORT_KEY", it) }
            .getOrNull() ?: return

        installCreatePreferences(loader, reflection)
        installOnActivityResult(loader, reflection)
        installOnPreferenceTreeClick(loader, reflection)
        installOnResume(loader, reflection)
        installOnBindViewHolder(loader, reflection)
        installInputSettingsSummary(loader)
    }

    fun dispose() {
        runCatching { importExecutor.shutdownNow() }
            .onFailure { Log.w("GenericIme", "dispose importExecutor failed", it) }
        importBusy.set(false)
        synchronized(states) { states.clear() }
        pendingImportSlot = 0
        currentFragment = null
    }

    /** Show the active custom scheme name in the "输入设置" Wubi row status text. */
    private fun installInputSettingsSummary(loader: ClassLoader) {
        val target = runCatching {
            Class.forName("com.coui.appcompat.preference.COUIPreference", false, loader)
                .getDeclaredMethod("setStatusText1", CharSequence::class.java)
        }.onFailure { Log.e(TAG, "$FIELD: COUIPreference#setStatusText1 not found", it) }
            .getOrNull() ?: return
        Log.i(TAG, "$FIELD: hook ${target.declaringClass.name}#setStatusText1 wubiStatus")
        YukiHookBridge.hook(target) { chain ->
                val key = runCatching { callMethod(chain.thisObject, "getKey") as? String }.getOrNull()
                val active = if (key == "key_wubi_ime") {
                    runCatching { SchemeRegistryStore.active() }.getOrNull()
                } else {
                    null
                }
                if (active != null && active.name.isNotBlank()) {
                    val args = chain.args.toTypedArray()
                    val original = args.firstOrNull()
                    args[0] = active.name
                    Log.i(TAG, "$FIELD: inputSettings wubiStatus '$original' -> '${active.name}'")
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            }
    }

    private fun installCreatePreferences(loader: ClassLoader, reflection: Reflection) {
        val profile = TargetRuntime.current.settings
        val fragmentClass = runCatching { Class.forName(profile.fragmentClass, false, loader) }
            .onFailure { Log.e(TAG, "$FIELD: fragment class not found key=$IMPORT_KEY", it) }
            .getOrNull() ?: return

        val target = fragmentClass.declaredMethods.firstOrNull { method ->
            method.name == profile.onCreatePreferencesMethod &&
                method.parameterTypes.size == 2 &&
                method.parameterTypes[0] == Bundle::class.java &&
                method.parameterTypes[1].isAssignableFrom(String::class.java)
        }
        if (target == null) {
            Log.e(TAG, "$FIELD: ${profile.onCreatePreferencesMethod} not found key=$IMPORT_KEY")
            return
        }

        Log.i(TAG, "$FIELD: hook ${fragmentClass.name}#${target.name} key=$IMPORT_KEY")
        YukiHookBridge.hook(target) { chain ->
                val result = chain.proceed()
                runCatching { inject(chain.thisObject, reflection) }
                    .onFailure { Log.e(TAG, "$FIELD: inject failed key=$IMPORT_KEY", it) }
                result
            }
    }

    private fun installOnActivityResult(loader: ClassLoader, reflection: Reflection) {
        val profile = TargetRuntime.current.settings
        val fragmentClass = runCatching { Class.forName(profile.fragmentClass, false, loader) }
            .onFailure { Log.e(TAG, "$FIELD: ${profile.fragmentClass} not found key=$IMPORT_KEY", it) }
            .getOrNull() ?: return

        // OPlus obfuscates androidx.fragment.app.Fragment, so resolve the method on the
        // concrete settings fragment and its superclass chain instead of by library name.
        var target: Method? = null
        var current: Class<*>? = fragmentClass
        while (current != null && target == null) {
            val cls = current
            target = runCatching {
                cls.getDeclaredMethod(
                    profile.onActivityResultMethod,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Intent::class.java,
                )
            }.getOrNull()
            current = cls.superclass
        }
        if (target == null) {
            Log.e(TAG, "$FIELD: ${profile.onActivityResultMethod} not found on ${fragmentClass.name} hierarchy key=$IMPORT_KEY")
            return
        }

        Log.i(TAG, "$FIELD: hook ${target.declaringClass.name}#${target.name} key=$IMPORT_KEY")
        YukiHookBridge.hook(target) { chain ->
                runCatching { handleActivityResult(chain.thisObject, chain.args, reflection) }
                    .onFailure { Log.e(TAG, "$FIELD: handleActivityResult failed key=$IMPORT_KEY", it) }
                chain.proceed()
            }
    }

    private fun installOnPreferenceTreeClick(loader: ClassLoader, reflection: Reflection) {
        val profile = TargetRuntime.current.settings
        val target = runCatching {
            Class.forName(profile.fragmentClass, false, loader)
                .getDeclaredMethod("onPreferenceTreeClick", reflection.preferenceClass)
        }.onFailure { Log.e(TAG, "$FIELD: onPreferenceTreeClick not found key=$IMPORT_KEY", it) }
            .getOrNull() ?: return
        Log.i(TAG, "$FIELD: hook ${target.declaringClass.name}#${target.name} builtIn=${profile.builtInSchemeKeys}")
        YukiHookBridge.hook(target) { chain ->
                val result = chain.proceed()
                val pref = chain.args.firstOrNull()
                val key = if (pref != null) runCatching { callMethod(pref, "getKey") as? String }.getOrNull() else null
                if (key in profile.builtInSchemeKeys) {
                    val ok = runCatching { SchemaImportCoordinator.activateBuiltIn() }
                        .onFailure { Log.e(TAG, "$FIELD: activateBuiltIn failed key=$key", it) }
                        .getOrDefault(false)
                    logUi("builtin_select", key.orEmpty(), 0, ok)
                    if (ok) restartKernel(reflection)
                    runCatching { syncRadioState(chain.thisObject, reflection, stateFor(chain.thisObject)) }
                        .onFailure { Log.e(TAG, "$FIELD: syncRadioState after builtin failed", it) }
                }
                result
            }
    }

    private fun installOnResume(loader: ClassLoader, reflection: Reflection) {
        val profile = TargetRuntime.current.settings
        val target = runCatching {
            Class.forName(profile.fragmentClass, false, loader).getDeclaredMethod("onResume")
        }.onFailure { Log.e(TAG, "$FIELD: onResume not found key=$IMPORT_KEY", it) }
            .getOrNull() ?: return
        YukiHookBridge.hook(target) { chain ->
                val result = chain.proceed()
                runCatching { syncRadioState(chain.thisObject, reflection, stateFor(chain.thisObject)) }
                    .onFailure { Log.e(TAG, "$FIELD: syncRadioState onResume failed", it) }
                result
            }
    }

    private fun installOnBindViewHolder(loader: ClassLoader, reflection: Reflection) {
        val target = reflection.onBindViewHolder ?: run {
            Log.e(TAG, "$FIELD: onBindViewHolder not found key=$IMPORT_KEY")
            return
        }
        YukiHookBridge.hook(target) { chain ->
                val result = chain.proceed()
                runCatching { attachLongClick(chain.thisObject, chain.args.firstOrNull(), reflection) }
                    .onFailure { Log.e(TAG, "$FIELD: attachLongClick failed", it) }
                runCatching { ensureImportArrow(chain.thisObject, chain.args.firstOrNull(), reflection) }
                    .onFailure { Log.e(TAG, "$FIELD: ensureImportArrow failed", it) }
                result
            }
    }

    /** Attach COUI's standard jump-arrow widget to the "导入自定义方案" row view. */
    private fun ensureImportArrow(preference: Any, holder: Any?, reflection: Reflection) {
        if (holder == null) return
        val key = runCatching { callMethod(preference, "getKey") as? String }.getOrNull()
        if (key != IMPORT_KEY) return
        val itemView = itemViewOf(holder) ?: return
        val resources = itemView.context.resources
        val containerId = resources.getIdentifier(
            "customLinearLayoutForList",
            "id",
            "com.oplus.keyboard",
        )
        val arrowId = resources.getIdentifier(
            "coui_preference_widget_jump",
            "id",
            "com.oplus.keyboard",
        )
        val drawableId = resources.getIdentifier(
            "coui_btn_next",
            "drawable",
            "com.oplus.keyboard",
        )
        val container = (if (containerId != 0) itemView.findViewById<ViewGroup>(containerId) else null)
            ?: (itemView as? ViewGroup) ?: return
        var arrow = itemView.findViewById<ImageView>(arrowId)
            ?: container.findViewById<ImageView>(arrowId)
        if (arrow == null) {
            arrow = ImageView(itemView.context).apply {
                id = arrowId
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                if (drawableId != 0) {
                    setImageDrawable(androidx.core.content.res.ResourcesCompat.getDrawable(resources, drawableId, context.theme))
                }
            }
            container.addView(
                arrow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ).apply {
                    gravity = android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL
                    marginStart = (8 * resources.displayMetrics.density).toInt()
                },
            )
        }
        arrow.visibility = View.VISIBLE
        Log.i(
            TAG,
            "$FIELD: ensureImportArrow ok container=${container.javaClass.simpleName} " +
                "arrowId=$arrowId drawable=$drawableId",
        )
    }

    private fun attachLongClick(
        preference: Any,
        holder: Any?,
        reflection: Reflection,
    ) {
        if (holder == null) return
        val key = runCatching { callMethod(preference, "getKey") as? String }.getOrNull() ?: return
        val slot = slotFromKey(key) ?: return
        val hasEntry = runCatching {
            SchemeRegistryStore.read().schemes.any { it.slot == slot }
        }.getOrDefault(false)
        val view = itemViewOf(holder) ?: return
        runCatching {
            val titleView = view.findViewById<TextView>(android.R.id.title)
            titleView.maxLines = 1
            titleView.ellipsize = TextUtils.TruncateAt.END
        }.onFailure { Log.e(TAG, "$FIELD: style title failed key=$key slot=$slot", it) }
        view.setOnLongClickListener(
            if (!hasEntry) null else View.OnLongClickListener {
                val fragment = currentFragment ?: return@OnLongClickListener false
                showDeleteConfirmDialog(fragment, reflection, slot, stateFor(fragment))
                true
            }
        )
        view.isLongClickable = hasEntry
    }

    private fun itemViewOf(holder: Any): View? {
        var cls: Class<*>? = holder.javaClass
        while (cls != null) {
            val field = runCatching { cls.getDeclaredField("itemView") }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return field.get(holder) as? View
            }
            cls = cls.superclass
        }
        return null
    }

    private fun slotFromKey(key: String): Int? =
        key.takeIf { it.startsWith(SLOT_KEY_PREFIX) }
            ?.removePrefix(SLOT_KEY_PREFIX)
            ?.toIntOrNull()
            ?.takeIf { it in 1..MAX_SLOTS }

    private fun syncRadioState(fragment: Any, reflection: Reflection, state: UiState) {
        val setter = reflection.setChecked
        val registry = runCatching { SchemeRegistryStore.read() }
            .onFailure { Log.e(TAG, "$FIELD: read registry failed key=$SLOT_KEY_PREFIX", it) }
            .getOrDefault(SchemeRegistry(0, emptyList()))
        for (slot in 1..MAX_SLOTS) {
            val preference = state.slotPreferences[slot - 1] ?: findPreference(fragment, reflection, slotKey(slot))
                ?: continue
            val checked = registry.activeSlot == slot && registry.schemes.any { it.slot == slot }
            runCatching { setter.invoke(preference, checked) }
                .onFailure { Log.e(TAG, "$FIELD: setChecked failed key=${slotKey(slot)} slot=$slot", it) }
        }
        val builtInKeys = TargetRuntime.current.settings.builtInSchemeKeys
        val selectedBuiltIn = if (registry.activeSlot == 0) {
            val context = runCatching { callMethod(fragment, "getContext") as? Context }.getOrNull()
            val chosen = context?.runCatching {
                getSharedPreferences("com.oplus.keyboard_preferences", Context.MODE_PRIVATE)
                    .getString("key_wubi_choose", "wubi86")
            }?.getOrNull() ?: "wubi86"
            when (chosen) {
                "wubi98" -> "wubi98"
                "wubi06" -> "wubi06"
                else -> "wubi86"
            }.also { Log.i(TAG, "$FIELD: syncRadioState builtin=$it") }
        } else {
            null
        }
        for (key in builtInKeys) {
            val preference = findPreference(fragment, reflection, key) ?: continue
            val checked = key == selectedBuiltIn
            runCatching { setter.invoke(preference, checked) }
                .onFailure { Log.e(TAG, "$FIELD: setChecked failed key=$key", it) }
        }
    }

    private fun inject(fragment: Any, reflection: Reflection) {
        val profile = TargetRuntime.current.settings
        val context = runCatching { callMethod(fragment, "getContext") as? Context }.getOrNull()
        if (context == null) {
            Log.i(TAG, "$FIELD: context unavailable key=$IMPORT_KEY")
            return
        }
        val screen = runCatching { callMethod(fragment, "getPreferenceScreen") }.getOrNull()
        if (screen == null || !reflection.preferenceGroupClass.isInstance(screen)) {
            Log.i(TAG, "$FIELD: preferenceScreen unavailable key=$IMPORT_KEY")
            return
        }

        val category = runCatching {
            callMethod(
                fragment,
                "findPreference",
                arrayOf<Class<*>>(CharSequence::class.java),
                arrayOf<Any?>(profile.schemeCategoryKey),
            )
        }.getOrNull()
        val inSchemeCategory = category != null && reflection.preferenceCategoryClass.isInstance(category)
        val parent = if (inSchemeCategory) category else screen
        val parentName = if (inSchemeCategory) profile.schemeCategoryKey else "preferenceScreen"
        val state = stateFor(fragment)
        state.parent = parent
        Log.i(TAG, "$FIELD: inject key=$IMPORT_KEY parent=$parentName")

        val settingsCategory = runCatching {
            callMethod(
                fragment,
                "findPreference",
                arrayOf<Class<*>>(CharSequence::class.java),
                arrayOf<Any?>(profile.settingsCategoryKey),
            )
        }.getOrNull()
        val inSettingsCategory = settingsCategory != null &&
            reflection.preferenceCategoryClass.isInstance(settingsCategory)
        val settingsParent = if (inSettingsCategory) settingsCategory else parent
        if (!inSettingsCategory) {
            GenericLog.w("$FIELD: settings category ${profile.settingsCategoryKey} not found, fallback parent=$parentName")
        }
        Log.i(
            TAG,
            "$FIELD: inject key=$Z_WILDCARD_KEY parent=" +
                if (inSettingsCategory) profile.settingsCategoryKey else parentName,
        )
        ensureZWildcardSwitch(context, fragment, settingsParent, reflection)
        ensureShortCodePrioritySwitch(context, fragment, settingsParent, reflection)

        currentFragment = fragment
        val registry = runCatching { SchemeRegistryStore.read() }
            .onFailure { Log.e(TAG, "$FIELD: read registry failed key=$SLOT_KEY_PREFIX", it) }
            .getOrDefault(SchemeRegistry(0, emptyList()))
        for (slot in 1..MAX_SLOTS) {
            val key = slotKey(slot)
            val entry = registry.schemes.firstOrNull { it.slot == slot }
            val existing = findPreference(fragment, reflection, key)
            if (entry == null) {
                if (existing != null) {
                    runCatching { reflection.removePreference.invoke(parent, existing) }
                        .onFailure { Log.e(TAG, "$FIELD: removePreference failed key=$key slot=$slot", it) }
                    Log.i(TAG, "$FIELD: hide empty slot key=$key slot=$slot")
                }
                state.slotPreferences[slot - 1] = null
                continue
            }
            val preference = ensurePreference(
                context,
                fragment,
                parent,
                reflection,
                key = key,
                slot = slot,
                title = entry.name,
                summary = describeScheme(entry),
                markStyle = true,
            ) {
                val ok = runCatching { SchemaImportCoordinator.switchScheme(slot) }
                    .onFailure { Log.e(TAG, "$FIELD: switchScheme failed key=$key slot=$slot", it) }
                    .getOrDefault(false)
                logUi("switch", key, slot, ok)
                if (ok) restartKernel(reflection)
                runCatching {
                    refreshSlotSummaries(fragment, reflection, state)
                    syncRadioState(fragment, reflection, state)
                }.let { }
            }
            state.slotPreferences[slot - 1] = preference
        }

        val full = registry.schemes.size >= MAX_SLOTS
        val importSummary = if (full) {
            "已达上限（${registry.schemes.size}/$MAX_SLOTS），删除后可继续导入"
        } else {
            "TXT/ZIP，最多 $MAX_SLOTS 个"
        }
        val importPref = ensurePreference(
            context,
            fragment,
            parent,
            reflection,
            key = IMPORT_KEY,
            slot = 0,
            title = "导入自定义方案",
            summary = importSummary,
        ) {
            requestImport(fragment, slot = 0, state = state, key = IMPORT_KEY)
        }
        reflection.setEnabled?.invoke(importPref, !full)
        Log.i(TAG, "$FIELD: import row key=$IMPORT_KEY count=${registry.schemes.size} full=$full")
        reorderSchemePreferences(parent, reflection, state)

        refreshSlotSummaries(fragment, reflection, state)
        syncRadioState(fragment, reflection, state)
    }

    /**
     * androidx.preference.PreferenceGroup keeps mPreferences sorted by Preference.order.
     * A newly injected slot gets Integer.MAX_VALUE then an auto-assigned incremental order,
     * while the already-existing import row keeps its smaller order — so simply remove/add
     * the import row re-inserts it at its old position. Assign explicit orders and re-add
     * every injected row so the import row is always last.
     */
    private fun reorderSchemePreferences(parent: Any, reflection: Reflection, state: UiState) {
        val setOrder = reflection.setOrder ?: return
        val ordered = mutableListOf<Pair<Any, Int>>()
        for (slot in 1..MAX_SLOTS) {
            val pref = state.slotPreferences[slot - 1] ?: continue
            val order = 100 + slot
            runCatching { setOrder.invoke(pref, order) }.let { }
            ordered += pref to order
        }
        val placeholderPref = runCatching {
            reflection.findPreferenceInGroup?.invoke(parent, IMPORTING_KEY)
        }.getOrNull()
        if (placeholderPref != null) {
            val order = 100 + MAX_SLOTS + 1
            runCatching { setOrder.invoke(placeholderPref, order) }.let { }
            ordered += placeholderPref to order
        }
        val importPref = runCatching {
            reflection.findPreferenceInGroup?.invoke(parent, IMPORT_KEY)
        }.getOrNull()
        if (importPref != null) {
            val importOrder = Int.MAX_VALUE - 1
            runCatching { setOrder.invoke(importPref, importOrder) }.let { }
            ordered += importPref to importOrder
        }
        for ((pref, order) in ordered) {
            val removed = runCatching {
                reflection.removePreference.invoke(parent, pref) as? Boolean
            }.getOrDefault(false)
            if (removed == true) {
                val added = runCatching {
                    reflection.addPreference.invoke(parent, pref) as? Boolean
                }.getOrDefault(false)
                val key = runCatching { callMethod(pref, "getKey") as? String }.getOrNull()
                Log.i(TAG, "$FIELD: reorder key=$key order=$order added=$added")
            }
        }
    }

    private fun ensurePreference(
        context: Context,
        fragment: Any,
        parent: Any,
        reflection: Reflection,
        key: String,
        slot: Int,
        title: String,
        summary: String,
        markStyle: Boolean = false,
        onClick: () -> Unit,
    ): Any {
        val preference = findPreference(fragment, reflection, key) ?: run {
            val created = if (markStyle) reflection.markConstructor.newInstance(context)
            else reflection.constructor.newInstance(context)
            val supportCardUse = if (markStyle) reflection.markSupportCardUse else reflection.setSupportCardUse
            supportCardUse?.invoke(created, true)
            reflection.setKey.invoke(created, key)
            reflection.setPersistent.invoke(created, false)
            val added = reflection.addPreference.invoke(parent, created)
            Log.i(TAG, "$FIELD: addPreference key=$key slot=$slot result=$added")
            created
        }
        reflection.setTitle.invoke(preference, title)
        reflection.setSummary.invoke(preference, summary)
        if (!markStyle && key == IMPORT_KEY) {
            applyJumpMark(preference, context, reflection)
        }
        reflection.setOnPreferenceClickListener.invoke(
            preference,
            newClickListener(reflection, key, slot, onClick),
        )
        return preference
    }

    private fun applyJumpMark(preference: Any, context: Context, reflection: Reflection) {
        val widgetLayoutId = context.resources.getIdentifier(
            "coui_preference_widget_jump",
            "layout",
            "com.oplus.keyboard",
        )
        if (widgetLayoutId != 0) {
            reflection.setWidgetLayoutResource?.invoke(preference, widgetLayoutId)
        }
        val resId = context.resources.getIdentifier(
            "coui_btn_next",
            "drawable",
            "com.oplus.keyboard",
        )
        if (resId == 0) {
            Log.w(TAG, "$FIELD: coui_btn_next drawable not found")
            return
        }
        val applied = runCatching {
            val drawable = androidx.core.content.res.ResourcesCompat.getDrawable(context.resources, resId, context.theme)
            reflection.setJumpDrawable?.invoke(preference, drawable)
                ?: reflection.setJumpInt?.invoke(preference, resId)
        }.isSuccess
        Log.i(TAG, "$FIELD: jumpMark key=$IMPORT_KEY widgetLayout=$widgetLayoutId resId=$resId applied=$applied")
    }

    private fun ensureZWildcardSwitch(
        context: Context,
        fragment: Any,
        parent: Any,
        reflection: Reflection,
    ) {
        val preference = findPreference(fragment, reflection, Z_WILDCARD_KEY) ?: run {
            val created = reflection.switchConstructor.newInstance(context)
            reflection.setKey.invoke(created, Z_WILDCARD_KEY)
            reflection.setPersistent.invoke(created, false)
            val added = reflection.addPreference.invoke(parent, created)
            Log.i(TAG, "$FIELD: addPreference key=$Z_WILDCARD_KEY result=$added")
            created
        }
        reflection.setTitle.invoke(preference, "Z 键通配符")
        reflection.setSummary.invoke(preference, "关闭后 Z 不再代替未知编码")
        val enabled = ZWildcardController.isEnabled()
        reflection.setChecked.invoke(preference, enabled)
        GenericLog.i("$FIELD: z_wildcard switch ready key=$Z_WILDCARD_KEY enabled=$enabled")
        reflection.setOnPreferenceChangeListener.invoke(
            preference,
            newChangeListener(reflection),
        )
        logUi("z_wildcard_state", Z_WILDCARD_KEY, 0, "enabled=$enabled")
    }

    private fun newChangeListener(
        reflection: Reflection,
    ): Any = Proxy.newProxyInstance(
        reflection.changeListenerClass.classLoader,
        arrayOf(reflection.changeListenerClass),
        InvocationHandler { proxy, method, args ->
            when (method.name) {
                reflection.changeCallback.name -> {
                    val enabled = args?.getOrNull(1) as? Boolean
                    if (enabled == null) {
                        GenericLog.w("$FIELD: z_wildcard invalid change value=${args?.getOrNull(1)}")
                        false
                    } else {
                        val ok = runCatching { ZWildcardController.setEnabled(enabled) }
                            .onFailure { GenericLog.e("$FIELD: z_wildcard toggle failed enabled=$enabled", it) }
                            .getOrDefault(false)
                        GenericLog.i("$FIELD: z_wildcard toggle enabled=$enabled applied=$ok")
                        logUi("z_wildcard", Z_WILDCARD_KEY, 0, "enabled=$enabled applied=$ok")
                        ok
                    }
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "$FIELD:z-wildcard-listener"
                else -> null
            }
        },
    )

    private fun ensureShortCodePrioritySwitch(
        context: Context,
        fragment: Any,
        parent: Any,
        reflection: Reflection,
    ) {
        val preference = findPreference(fragment, reflection, SHORT_CODE_PRIORITY_KEY) ?: run {
            val created = reflection.switchConstructor.newInstance(context)
            reflection.setKey.invoke(created, SHORT_CODE_PRIORITY_KEY)
            reflection.setPersistent.invoke(created, false)
            val added = reflection.addPreference.invoke(parent, created)
            Log.i(TAG, "$FIELD: addPreference key=$SHORT_CODE_PRIORITY_KEY result=$added")
            created
        }
        reflection.setTitle.invoke(preference, "简码优先")
        reflection.setSummary.invoke(preference, "按虎码官方码表顺序排列简码候选")
        val enabled = ShortCodePriorityHook.isEnabled()
        reflection.setChecked.invoke(preference, enabled)
        val listener = Proxy.newProxyInstance(
            reflection.changeListenerClass.classLoader,
            arrayOf(reflection.changeListenerClass),
            InvocationHandler { proxy, method, args ->
                when (method.name) {
                    reflection.changeCallback.name -> {
                        val next = args?.getOrNull(1) as? Boolean
                        if (next == null) {
                            false
                        } else {
                            val ok = ShortCodePriorityHook.setEnabled(next)
                            GenericLog.i("$FIELD: short_code_priority toggle enabled=$next applied=$ok")
                            logUi("short_code_priority", SHORT_CODE_PRIORITY_KEY, 0, "enabled=$next applied=$ok")
                            ok
                        }
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "$FIELD:short-code-priority-listener"
                    else -> null
                }
            },
        )
        reflection.setOnPreferenceChangeListener.invoke(preference, listener)
        GenericLog.i("$FIELD: short_code_priority switch ready key=$SHORT_CODE_PRIORITY_KEY enabled=$enabled")
    }

    private fun newClickListener(
        reflection: Reflection,
        key: String,
        slot: Int,
        onClick: () -> Unit,
    ): Any = Proxy.newProxyInstance(
        reflection.listenerClass.classLoader,
        arrayOf(reflection.listenerClass),
        InvocationHandler { proxy, method, args ->
            when (method.name) {
                reflection.clickCallback.name -> {
                    Log.i(TAG, "$FIELD: click key=$key slot=$slot")
                    onClick()
                    true
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "$FIELD:listener:$key"
                else -> null
            }
        },
    )

    private fun showDeleteConfirmDialog(
        fragment: Any,
        reflection: Reflection,
        slot: Int,
        state: UiState,
    ) {
        val context = runCatching { callMethod(fragment, "getContext") as? Context }.getOrNull()
        if (context == null) {
            Log.i(TAG, "$FIELD: dialog context unavailable key=${slotKey(slot)} slot=$slot")
            return
        }
        val entry = runCatching {
            SchemeRegistryStore.read().schemes.firstOrNull { it.slot == slot }
        }.onFailure { Log.e(TAG, "$FIELD: read registry failed key=${slotKey(slot)} slot=$slot", it) }
            .getOrNull()
        if (entry == null) return
        val key = slotKey(slot)
        val title = "删除自定义方案 $slot？"
        val message = "将删除「${entry.name}」。若是当前方案，会恢复到内置词库。"
        Log.i(TAG, "$FIELD: delete confirm key=$key slot=$slot name=${entry.name}")
        val positive = DialogInterface.OnClickListener { _: DialogInterface, _: Int ->
            val ok = runCatching { SchemaImportCoordinator.deleteScheme(slot) }
                .onFailure { Log.e(TAG, "$FIELD: deleteScheme failed key=$key slot=$slot", it) }
                .getOrDefault(false)
            logUi("delete", key, slot, ok)
            if (ok) restartKernel(reflection)
            runCatching { inject(fragment, reflection) }
                .onFailure { Log.e(TAG, "$FIELD: refresh after delete failed key=$key slot=$slot", it) }
                .let { }
        }
        val negative = DialogInterface.OnClickListener { _: DialogInterface, _: Int -> }

        val builder = reflection.couiDialogConstructor?.let { ctor ->
            runCatching { ctor.newInstance(context) }.getOrNull()
        }
        val couiReady = builder != null &&
            reflection.couiDialogSetTitle != null &&
            reflection.couiDialogSetMessage != null &&
            reflection.couiDialogSetNeutral != null &&
            reflection.couiDialogSetNegative != null &&
            reflection.couiDialogShow != null
        if (couiReady) {
            val blurApplied = reflection.couiDialogSetBlur?.let { method ->
                runCatching { method.invoke(builder, true) }.isSuccess
            } ?: false
            val shown = runCatching {
                reflection.couiDialogSetTitle.invoke(builder, title)
                reflection.couiDialogSetMessage.invoke(builder, message)
                // In COUIAlertDialog_BottomWarning, neutral button uses
                // COUIAlertDialogBottomButtonSecondary.Last (coui_btn_error_text_color).
                reflection.couiDialogSetNeutral.invoke(builder, "删除", positive)
                reflection.couiDialogSetNegative.invoke(builder, "取消", negative)
                reflection.couiDialogShow.invoke(builder)
            }.isSuccess
            if (shown) {
                Log.i(TAG, "$FIELD: delete dialog style=coui-warning blur=$blurApplied key=$key slot=$slot")
                return
            }
            Log.w(TAG, "$FIELD: COUI dialog failed, fallback to system AlertDialog key=$key slot=$slot")
        }
        AlertDialog.Builder(context)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("删除", positive)
            .setNegativeButton("取消", negative)
            .show()
        Log.i(TAG, "$FIELD: delete dialog style=android key=$key slot=$slot")
    }

    private fun requestImport(fragment: Any, slot: Int, state: UiState, key: String) {
        val count = runCatching { SchemeRegistryStore.read().schemes.size }.getOrDefault(0)
        if (count >= MAX_SLOTS) {
            Log.i(TAG, "$FIELD: import blocked at capacity key=$key slot=$slot count=$count")
            return
        }
        pendingImportSlot = slot
        state.pendingImportSlot = slot
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val launched = runCatching {
            callMethod(
                fragment,
                "startActivityForResult",
                arrayOf<Class<*>>(Intent::class.java, Int::class.javaPrimitiveType!!),
                arrayOf<Any?>(intent, REQUEST_OPEN_DOCUMENT),
            )
            true
        }.onFailure { Log.e(TAG, "$FIELD: startActivityForResult failed key=$key slot=$slot", it) }
            .getOrDefault(false)
        if (!launched) {
            pendingImportSlot = 0
            state.pendingImportSlot = 0
        }
        logUi("import_pick", key, slot, launched)
    }

    private fun handleActivityResult(
        fragment: Any,
        args: List<Any?>,
        reflection: Reflection,
    ) {
        if (fragment.javaClass.name != TargetRuntime.current.settings.fragmentClass) return
        if (args.size < 3) return
        val requestCode = args[0] as? Int ?: return
        val resultCode = args[1] as? Int ?: return
        if (requestCode != REQUEST_OPEN_DOCUMENT || resultCode != Activity.RESULT_OK) return
        val data = args[2] as? Intent ?: return
        val uri = data.data ?: run {
            Log.i(TAG, "$FIELD: onActivityResult missing uri key=$IMPORT_KEY slot=0")
            return
        }

        val state = stateFor(fragment)
        val slot = state.pendingImportSlot.takeIf { it > 0 } ?: pendingImportSlot
        val schemeCount = runCatching { SchemeRegistryStore.read().schemes.size }.getOrDefault(0)
        if (slot == 0 && schemeCount >= MAX_SLOTS) {
            Log.w(TAG, "$FIELD: onActivityResult capacity reached count=$schemeCount")
            return
        }
        val context = runCatching { callMethod(fragment, "getContext") as? Context }.getOrNull()
        if (context == null) {
            Log.e(TAG, "$FIELD: onActivityResult context unavailable key=$IMPORT_KEY slot=$slot")
            return
        }
        val displayName = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "custom_scheme_slot_$slot"
        Log.i(TAG, "$FIELD: onActivityResult key=$IMPORT_KEY slot=$slot uri=$uri displayName=$displayName")

        if (!importBusy.compareAndSet(false, true)) {
            Log.w(TAG, "$FIELD: import already in progress slot=$slot")
            return
        }
        val parent = state.parent ?: runCatching {
            callMethod(fragment, "getPreferenceScreen")
        }.getOrNull()
        if (parent == null) {
            Log.e(TAG, "$FIELD: onActivityResult parent unavailable key=$IMPORT_KEY slot=$slot")
            importBusy.set(false)
            return
        }
        val appContext = context.applicationContext
        showImportPlaceholder(fragment, parent, reflection, state, displayName)
        ensureImportExecutor()
        val submitted = runCatching {
            importExecutor.execute {
            val ok = runCatching {
                SchemaImportCoordinator.importFromUri(uri, appContext, slot, displayName)
            }.onFailure { Log.e(TAG, "$FIELD: importFromUri failed key=$IMPORT_KEY slot=$slot", it) }
                .getOrDefault(false)
            Handler(Looper.getMainLooper()).post {
                pendingImportSlot = 0
                state.pendingImportSlot = 0
                removeImportPlaceholder(parent, reflection)
                logUi("import", if (slot > 0) slotKey(slot) else IMPORT_KEY, slot, ok)
                runCatching { inject(fragment, reflection) }
                    .onFailure { Log.e(TAG, "$FIELD: refresh after import failed key=$IMPORT_KEY slot=$slot", it) }
                if (ok) restartKernel(reflection)
                importBusy.set(false)
            }
            }
        }.onFailure {
            Log.e(TAG, "$FIELD: importExecutor rejected key=$IMPORT_KEY slot=$slot", it)
            importBusy.set(false)
        }.isSuccess
        if (!submitted) {
            Handler(Looper.getMainLooper()).post {
                pendingImportSlot = 0
                state.pendingImportSlot = 0
                removeImportPlaceholder(parent, reflection)
            }
        }
    }

    private fun showImportPlaceholder(
        fragment: Any,
        parent: Any,
        reflection: Reflection,
        state: UiState,
        displayName: String,
    ) {
        val context = runCatching { callMethod(fragment, "getContext") as? Context }.getOrNull() ?: return
        val pref = ensurePreference(
            context,
            fragment,
            parent,
            reflection,
            key = IMPORTING_KEY,
            slot = 0,
            title = "正在导入…",
            summary = displayName,
        ) { }
        reflection.setEnabled?.invoke(pref, false)
        reorderSchemePreferences(parent, reflection, state)
        Log.i(TAG, "$FIELD: import placeholder shown name=$displayName")
    }

    private fun removeImportPlaceholder(parent: Any, reflection: Reflection) {
        val pref = runCatching {
            reflection.findPreferenceInGroup?.invoke(parent, IMPORTING_KEY)
        }.getOrNull() ?: return
        val removed = runCatching {
            reflection.removePreference.invoke(parent, pref) as? Boolean
        }.getOrDefault(false)
        Log.i(TAG, "$FIELD: import placeholder removed=$removed")
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
        }
    }.onFailure { Log.w(TAG, "$FIELD: queryDisplayName failed key=$IMPORT_KEY", it) }
        .getOrNull()?.takeIf { it.isNotBlank() }

    private fun refreshSlotSummaries(fragment: Any, reflection: Reflection, state: UiState) {
        val registry = runCatching { SchemeRegistryStore.read() }
            .onFailure { Log.e(TAG, "$FIELD: read registry failed key=$SLOT_KEY_PREFIX", it) }
            .getOrDefault(SchemeRegistry(0, emptyList()))

        for (slot in 1..MAX_SLOTS) {
            val key = slotKey(slot)
            val preference = state.slotPreferences[slot - 1] ?: findPreference(fragment, reflection, key)
            if (preference == null) {
                Log.i(TAG, "$FIELD: refresh skipped key=$key slot=$slot reason=preference_missing")
                continue
            }
            val entry = registry.schemes.firstOrNull { it.slot == slot }
            if (entry == null) continue
            runCatching {
                reflection.setTitle.invoke(preference, entry.name)
                reflection.setSummary.invoke(preference, describeScheme(entry))
            }.onFailure { Log.e(TAG, "$FIELD: refresh preference failed key=$key slot=$slot", it) }
        }
    }

    private fun describeScheme(entry: SchemeEntry): String {
        val paths = (entry.tables.values + entry.inputPaths.values)
            .mapNotNull { it.takeIf { path -> path.isNotBlank() }?.let(::File) }
            .distinctBy { it.absolutePath }
            .filter { it.isFile }
        val size = entry.sourceSize.takeIf { it > 0 } ?: paths.sumOf { it.length() }
        val count = entry.entryCount.takeIf { it > 0 } ?: paths.sumOf(::countSchemeLines)
        return "${formatBytes(size)} · $count 条编码"
    }

    private fun countSchemeLines(file: File): Long {
        val key = LineCountKey(file.absolutePath, file.length(), file.lastModified())
        synchronized(lineCountCache) { lineCountCache[key]?.let { return it } }
        val count = runCatching {
            file.useLines { lines -> lines.count { it.isNotBlank() }.toLong() }
        }.getOrDefault(0L)
        synchronized(lineCountCache) { lineCountCache[key] = count }
        return count
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 ->
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        bytes >= 1024L ->
            String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun findPreference(fragment: Any, reflection: Reflection, key: String): Any? {
        val fromFragment = runCatching {
            callMethod(
                fragment,
                "findPreference",
                arrayOf<Class<*>>(CharSequence::class.java),
                arrayOf<Any?>(key),
            )
        }.getOrNull()
        if (fromFragment != null) return fromFragment
        val screen = runCatching { callMethod(fragment, "getPreferenceScreen") }.getOrNull() ?: return null
        val finder = reflection.findPreferenceInGroup ?: return null
        return runCatching { finder.invoke(screen, key) }.getOrNull()
    }

    private fun stateFor(fragment: Any): UiState = synchronized(states) {
        states.getOrPut(fragment) { UiState() }
    }

    private fun slotKey(slot: Int): String = "$SLOT_KEY_PREFIX$slot"

    private fun logUi(action: String, key: String, slot: Int, result: Any?) {
        Log.i(TAG, "$FIELD: WUBI_UI action=$action key=$key slot=$slot result=$result")
    }

    /**
     * Reload the OPlus dictionary engine after staging a new wb.bin (custom or OEM).
     * Without this, the already-running kernel keeps the previously loaded dictionary
     * until the whole IME process is restarted.
     */
    private fun restartKernel(reflection: Reflection) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val kernelClass = Class.forName(
                    "com.oplus.keyboard.kernel.Kernel",
                    false,
                    reflection.loader,
                )
                val instance = kernelClass.getField("INSTANCE").get(null)
                val method = runCatching {
                    kernelClass.getDeclaredMethod("restartForVocabulary")
                }.getOrElse { kernelClass.getDeclaredMethod("restartEngine") }
                method.invoke(instance)
                Log.i(TAG, "$FIELD: kernel reload ok method=${method.name}")
            }.onFailure { Log.e(TAG, "$FIELD: kernel reload failed", it) }
        }
    }

    private fun callMethod(
        target: Any,
        name: String,
        paramTypes: Array<Class<*>> = emptyArray(),
        args: Array<Any?> = emptyArray(),
    ): Any? {
        val method = findMethod(target.javaClass, name, paramTypes)
            ?: throw NoSuchMethodException("${target.javaClass.name}#$name(${paramTypes.joinToString { it.name }})")
        return method.invoke(target, *args)
    }

    private fun findMethod(clazz: Class<*>, name: String, paramTypes: Array<Class<*>>): Method? {
        val key = MethodKey(clazz, name, paramTypes.toList())
        synchronized(methodCache) {
            if (methodCache.containsKey(key)) return methodCache[key]
        }
        var current: Class<*>? = clazz
        while (current != null) {
            current.declaredMethods.firstOrNull { matches(it, name, paramTypes) }?.let {
                synchronized(methodCache) { methodCache[key] = it }
                return it
            }
            current = current.superclass
        }
        val fallback = clazz.methods.firstOrNull { matches(it, name, paramTypes) }
        synchronized(methodCache) { methodCache[key] = fallback }
        return fallback
    }

    private fun matches(method: Method, name: String, paramTypes: Array<Class<*>>): Boolean {
        if (method.name != name || method.parameterTypes.size != paramTypes.size) return false
        return method.parameterTypes.indices.all { index ->
            val actual = method.parameterTypes[index]
            val expected = paramTypes[index]
            if (actual.isPrimitive || expected.isPrimitive) actual == expected
            else actual == expected || actual.isAssignableFrom(expected)
        }
    }
}
