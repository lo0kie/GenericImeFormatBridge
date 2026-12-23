package com.lookie.genericime.schema

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.util.Log
import com.lookie.genericime.core.ZWildcardController
import com.lookie.genericime.core.GenericImeRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime receiver registered inside the hooked keyboard process. This avoids
 * LSPosed remote-file visibility and ContentProvider visibility restrictions.
 *
 * 接收方案管理广播：导入 / 列表 / 切换 / 删除 / 恢复默认。
 * 所有命令统一输出 SCHEME_COMMAND 日志，便于 shell 侧解析。
 */
internal class KeyboardImportReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            ACTION_IMPORT, ACTION_IMPORT_FORMAT -> handleImport(context, intent, action)
            ACTION_LIST, ACTION_LIST_FORMATS -> handleList(context, action)
            ACTION_SWITCH, ACTION_ACTIVATE_FORMAT -> handleSwitch(intent, action)
            ACTION_DELETE, ACTION_DELETE_FORMAT -> handleDelete(intent, action)
            ACTION_RESTORE, ACTION_RESTORE_DEFAULT_FORMAT -> handleRestore(action)
            ACTION_Z_WILDCARD -> handleZWildcard(intent, action)
            else -> Unit
        }
    }

    // ------------------------------------------------------------------
    // 各命令处理
    // ------------------------------------------------------------------

    private fun handleImport(context: Context, intent: Intent, action: String) {
        val rawSlot = readRawSlot(intent)
        val slot = rawSlot ?: 0 // 0 = coordinator 默认槽位
        if (!isValidSlot(slot, allowZero = true)) {
            logCommand(action, rawSlot, "REJECTED", "invalid slot=$slot")
            return
        }
        val name = intent.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
        val format = intent.getStringExtra(EXTRA_FORMAT)?.takeIf { it.isNotBlank() }
        val formatVersion = intent.getStringExtra(EXTRA_FORMAT_VERSION)?.takeIf { it.isNotBlank() }
        val uri = readUri(intent)
        val ok = if (uri != null) {
            runCatching {
                SchemaImportCoordinator.importFromUri(uri, context, slot, name, format, formatVersion)
            }
                .onFailure { logError(action, slot, "importFromUri", it) }
                .getOrDefault(false)
        } else {
            val path = intent.getStringExtra(EXTRA_PATH)
            if (path.isNullOrBlank()) {
                logCommand(
                    action, slot.takeIf { it != 0 }, "REJECTED",
                    "missing path and uri format=${format ?: "-"} formatVersion=${formatVersion ?: "-"}"
                )
                return
            }
            runCatching {
                SchemaImportCoordinator.importFromPath(path, slot, name, format, formatVersion)
            }
                .onFailure { logError(action, slot, "importFromPath", it) }
                .getOrDefault(false)
        }
        val source = if (uri != null) "uri=$uri" else "path=${intent.getStringExtra(EXTRA_PATH)}"
        logCommand(
            action,
            slot.takeIf { it != 0 },
            if (ok) "OK" else "FAIL",
            "$source slot=$slot name=${name ?: "-"} format=${format ?: "-"} " +
                "formatVersion=${formatVersion ?: "-"}"
        )
        if (ok) refreshRuntime()
    }

    private fun handleList(context: Context, action: String) {
        val listing = runCatching { SchemaImportCoordinator.listSchemes() }
            .onFailure { logError(action, null, "listSchemes", it) }
            .getOrDefault("")
        logCommand(action, null, "OK", "schemes=${listing.replace("\n", " | ")}")
        runCatching {
            val result = Intent(SchemaImportReceiver.ACTION_LIST_RESULT)
                .setComponent(ComponentName(MODULE_PACKAGE, SchemaImportReceiver::class.java.name))
                .putExtra(SchemaImportReceiver.EXTRA_LIST, listing)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            context.sendBroadcast(result)
        }.onFailure { Log.w(TAG, "scheme list result broadcast failed", it) }
    }

    private fun handleSwitch(intent: Intent, action: String) {
        val slot = resolveTargetSlot(intent, action) ?: return
        val ok = runCatching { SchemaImportCoordinator.switchScheme(slot) }
            .onFailure { logError(action, slot, "switchScheme", it) }
            .getOrDefault(false)
        logCommand(action, slot, if (ok) "OK" else "FAIL", "switch slot=$slot")
        if (ok) refreshRuntime()
    }

    private fun handleDelete(intent: Intent, action: String) {
        val slot = resolveTargetSlot(intent, action) ?: return
        val ok = runCatching { SchemaImportCoordinator.deleteScheme(slot) }
            .onFailure { logError(action, slot, "deleteScheme", it) }
            .getOrDefault(false)
        logCommand(action, slot, if (ok) "OK" else "FAIL", "delete slot=$slot")
        if (ok) refreshRuntime()
    }

    private fun handleRestore(action: String) {
        val ok = runCatching { SchemaImportCoordinator.restoreDefault() }
            .onFailure { logError(action, null, "restoreDefault", it) }
            .getOrDefault(false)
        logCommand(action, null, if (ok) "OK" else "FAIL", "restore default")
        if (ok) refreshRuntime()
    }

    // ------------------------------------------------------------------
    // 参数解析
    // ------------------------------------------------------------------

    /** 返回 slot extra 原值；不存在返回 null。 */
    private fun readRawSlot(intent: Intent): Int? {
        if (!intent.hasExtra(EXTRA_SLOT)) return null
        return runCatching { intent.getIntExtra(EXTRA_SLOT, -1) }.getOrDefault(-1)
    }

    private fun isValidSlot(slot: Int, allowZero: Boolean): Boolean =
        slot in 1..3 || (allowZero && slot == 0)

    /**
     * 解析 switch/delete 的目标槽位：
     * 1) 显式 slot extra（1..3）；
     * 2) schemaId extra → 从 listSchemes 列表解析；
     * 3) 均缺失则 REJECTED。
     */
    private fun resolveTargetSlot(intent: Intent, action: String): Int? {
        val raw = readRawSlot(intent)
        if (raw != null) {
            if (!isValidSlot(raw, allowZero = false)) {
                logCommand(action, raw, "REJECTED", "invalid slot=$raw")
                return null
            }
            return raw
        }
        val schemaId = intent.getStringExtra(EXTRA_SCHEMA_ID)?.trim()
        if (schemaId.isNullOrEmpty()) {
            logCommand(action, null, "REJECTED", "missing slot and schemaId")
            return null
        }
        val listing = runCatching { SchemaImportCoordinator.listSchemes() }
            .onFailure { logError(action, null, "listSchemes(schemaId)", it) }
            .getOrDefault("")
        // 优先从注册表精确反查（接收器运行在键盘进程，可直接读注册表）；
        // 读不到时退回解析 listSchemes 文本。
        val slot = runCatching { SchemeRegistryStore.find(schemaId)?.slot }
            .onFailure { logError(action, null, "SchemeRegistryStore.find", it) }
            .getOrDefault(null)
            ?: resolveSlotFromListing(listing, schemaId)
        if (slot == null) {
            logCommand(action, null, "NOT_FOUND", "schemaId=$schemaId not found in scheme list")
        }
        return slot
    }

    /** 从 listSchemes 输出里把 schemaId 解析成槽位；先试 JSON，再按行文本。 */
    private fun resolveSlotFromListing(listing: String, schemaId: String): Int? {
        if (listing.isBlank()) return null
        runCatching {
            val trimmed = listing.trim()
            val array = when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("schemes")
                        ?: obj.optJSONArray("items")
                        ?: obj.optJSONArray("list")
                }
            }
            if (array != null) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("schemaId", obj.optString("id", ""))
                    if (id == schemaId) {
                        val s = obj.optInt("slot", -1)
                        if (s in 1..3) return s
                    }
                }
            }
        }.let { }
        for (line in listing.lines()) {
            if (!line.contains(schemaId)) continue
            extractSlotFromLine(line)?.let { return it }
        }
        return null
    }

    private val SLOT_INLINE = Regex("slot\\s*[=:]?\\s*([1-3])\\b", RegexOption.IGNORE_CASE)
    private val SLOT_BRACKET = Regex("[\\[(]\\s*([1-3])\\s*[\\])]")
    private val SLOT_PREFIX = Regex("^\\s*([1-3])\\s*[\\-.:|)]")

    private fun extractSlotFromLine(line: String): Int? {
        SLOT_INLINE.find(line)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        SLOT_BRACKET.find(line)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        SLOT_PREFIX.find(line)?.let {
            return it.groupValues[1].toIntOrNull()
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun readUri(intent: Intent): Uri? {
        val stream: Uri? = intent.getParcelableExtra(Intent.EXTRA_STREAM)
        if (stream != null) return stream
        val clip: ClipData? = intent.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val uri = clip.getItemAt(i).uri
                if (uri != null) return uri
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // 日志 / 运行时刷新
    // ------------------------------------------------------------------

    private fun logCommand(action: String, slot: Int?, result: String, detail: String) {
        val slotText = slot?.toString() ?: "-"
        Log.i(
            TAG,
            "SCHEME_COMMAND action=$action slot=$slotText result=$result detail=$detail"
        )
        Log.i(
            TAG,
            "FORMAT_COMMAND action=$action slot=$slotText result=$result detail=$detail"
        )
    }

    private fun handleZWildcard(intent: Intent, action: String) {
        val enabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
        val ok = runCatching { ZWildcardController.setEnabled(enabled) }
            .onFailure { Log.e(TAG, "$action failed", it) }
            .getOrDefault(false)
        logCommand(action, null, if (ok) "OK" else "ERROR", "enabled=$enabled")
    }

    private fun logError(action: String, slot: Int?, where: String, t: Throwable) {
        val slotText = slot?.toString() ?: "-"
        val detail = "$where failed: ${t.message}"
        Log.e(
            TAG,
            "SCHEME_COMMAND action=$action slot=$slotText result=ERROR detail=$detail",
            t
        )
        Log.e(
            TAG,
            "FORMAT_COMMAND action=$action slot=$slotText result=ERROR detail=$detail",
            t
        )
    }

    private fun refreshRuntime() {
        runCatching {
            GenericImeRuntime.prepare()
            GenericImeRuntime.buildIfNeeded()
            GenericImeRuntime.stageIfPresent()
        }.onFailure { Log.e(TAG, "runtime build/stage failed after scheme command", it) }
    }

    companion object {
        private const val MODULE_PACKAGE = "io.github.lo0kie.genericime"
        const val ACTION = "io.github.lo0kie.genericime.IMPORT_SCHEMA"
        const val ACTION_IMPORT = ACTION
        const val ACTION_LIST = "io.github.lo0kie.genericime.LIST_SCHEMES"
        const val ACTION_SWITCH = "io.github.lo0kie.genericime.SWITCH_SCHEME"
        const val ACTION_DELETE = "io.github.lo0kie.genericime.DELETE_SCHEME"
        const val ACTION_RESTORE = "io.github.lo0kie.genericime.RESTORE_DEFAULT_SCHEME"
        const val ACTION_Z_WILDCARD = "io.github.lo0kie.genericime.SET_Z_WILDCARD"
        const val ACTION_IMPORT_FORMAT = "io.github.lo0kie.genericime.IMPORT_FORMAT"
        const val ACTION_LIST_FORMATS = "io.github.lo0kie.genericime.LIST_FORMATS"
        const val ACTION_ACTIVATE_FORMAT = "io.github.lo0kie.genericime.ACTIVATE_FORMAT"
        const val ACTION_DELETE_FORMAT = "io.github.lo0kie.genericime.DELETE_FORMAT"
        const val ACTION_RESTORE_DEFAULT_FORMAT = "io.github.lo0kie.genericime.RESTORE_DEFAULT_FORMAT"

        const val EXTRA_PATH = "path"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_NAME = "name"
        const val EXTRA_SCHEMA_ID = "schemaId"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_FORMAT = "format"
        const val EXTRA_FORMAT_VERSION = "formatVersion"

        const val TAG = "GenericIme"
        private val registered = AtomicBoolean(false)
        private var activeContext: Application? = null
        private var activeReceiver: KeyboardImportReceiver? = null

        fun register(): Boolean {
            if (!registered.compareAndSet(false, true)) return false
            val context = try {
                val thread = Class.forName("android.app.ActivityThread")
                val method = thread.getDeclaredMethod("currentApplication")
                method.isAccessible = true
                method.invoke(null) as? Context
            } catch (t: Throwable) {
                Log.w(TAG, "runtime receiver context failed error=${t.message}")
                registered.set(false)
                null
            } ?: run {
                registered.set(false)
                return false
            }
            val filter = IntentFilter().apply {
                addAction(ACTION_IMPORT)
                addAction(ACTION_LIST)
                addAction(ACTION_SWITCH)
                addAction(ACTION_DELETE)
                addAction(ACTION_RESTORE)
                addAction(ACTION_IMPORT_FORMAT)
                addAction(ACTION_LIST_FORMATS)
                addAction(ACTION_ACTIVATE_FORMAT)
                addAction(ACTION_DELETE_FORMAT)
                addAction(ACTION_RESTORE_DEFAULT_FORMAT)
                addAction(ACTION_Z_WILDCARD)
            }
            runCatching {
                val receiver = KeyboardImportReceiver()
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                activeContext = context.applicationContext as? Application
                activeReceiver = receiver
            }.onFailure {
                registered.set(false)
                Log.e(TAG, "runtime receiver register failed", it)
                return false
            }
            Log.i(TAG, "runtime scheme-command receiver registered actions=${filter.countActions()}")
            return true
        }

        fun unregister() {
            if (!registered.compareAndSet(true, false)) return
            runCatching {
                activeContext?.unregisterReceiver(activeReceiver)
            }.onFailure { Log.w(TAG, "runtime receiver unregister failed", it) }
            activeContext = null
            activeReceiver = null
        }
    }
}
