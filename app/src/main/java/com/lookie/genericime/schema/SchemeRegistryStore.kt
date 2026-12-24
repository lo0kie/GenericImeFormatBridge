package com.lookie.genericime.schema

import android.util.Log
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.format.FormatIds
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object SchemeRegistryStore {
    val ROOT: String get() = TargetRuntime.current.schemesDir
    val REGISTRY_FILE: String get() = "$ROOT/registry.json"
    const val EXPORT_FILE = "/data/local/tmp/genericime_format_import/schemes.json"

    const val STATUS_ACTIVE = "active"
    const val STATUS_STANDBY = "standby"
    const val STATUS_FAILED = "failed"

    const val MODE_BUILD = "build"
    const val MODE_PREBUILT = "prebuilt"

    const val CAPACITY = 3

    private const val TAG = "GenericIme"
    private const val MAX_SLOTS = CAPACITY
    private data class RegistryCacheKey(val path: String, val length: Long, val modified: Long)
    private data class RegistryCacheValue(val key: RegistryCacheKey, val registry: SchemeRegistry)
    @Volatile private var registryCache: RegistryCacheValue? = null

    /** Generic roles plus profile legacy aliases; no longer the sole write logic. */
    private val TABLE_KEYS: Set<String>
        get() = (FormatIds.ROLE_ALIASES.keys +
            TargetRuntime.current.legacyTableKeys.keys +
            TargetRuntime.current.legacyTableKeys.values +
            TargetRuntime.current.tableRoles).toSet()

    private val PRIMARY_TABLE_KEY: String
        get() = TargetRuntime.current.legacyTableKeys[TargetRuntime.current.defaultTableRole]
            ?: TargetRuntime.current.defaultTableRole

    fun slotDir(slot: Int): String = "$ROOT/slot$slot"

    fun read(): SchemeRegistry {
        val file = File(REGISTRY_FILE)
        val cacheKey = RegistryCacheKey(file.absolutePath, file.length(), file.lastModified())
        registryCache?.takeIf { it.key == cacheKey }?.let { return it.registry }
        if (!file.exists()) return emptyRegistry()

        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.w(TAG, "read registry failed path=${file.absolutePath} error=${t.message}", t)
            backupOrDelete(file)
            return emptyRegistry()
        }

        if (text.isBlank()) {
            Log.w(TAG, "corrupt registry path=${file.absolutePath} reason=empty")
            backupOrDelete(file)
            return emptyRegistry()
        }

        return try {
            val parsed = parseRegistry(JSONObject(text))
            registryCache = RegistryCacheValue(cacheKey, parsed)
            parsed
        } catch (t: Throwable) {
            Log.w(TAG, "corrupt registry path=${file.absolutePath} error=${t.message}", t)
            backupOrDelete(file)
            emptyRegistry()
        }
    }

    fun write(registry: SchemeRegistry) {
        val normalized = normalize(registry)
        writeAtomic(File(REGISTRY_FILE), toJson(normalized).toString(2))
    }

    fun clear() {
        deleteIfExists(File(REGISTRY_FILE))
        deleteIfExists(File("$REGISTRY_FILE.tmp"))
        registryCache = null
    }

    fun upsert(entry: SchemeEntry): SchemeRegistry {
        val id = entry.id.trim()
        require(id.isNotEmpty()) { "EMPTY_SCHEME_ID" }

        val current = read()
        val existing = current.schemes.firstOrNull { it.id == id }
        val normalizedEntry = if (existing != null) {
            val target = normalizeEntry(entry.copy(id = id), existing.slot)
            if (entry.createdAt <= 0L && existing.createdAt > 0L) {
                target.copy(createdAt = existing.createdAt)
            } else {
                target
            }
        } else {
            val slot = nextFreeSlotIn(current) ?: throw IllegalStateException("MAX_SLOTS_EXHAUSTED")
            normalizeEntry(entry.copy(id = id), slot)
        }

        val schemes = current.schemes
            .filter { it.slot != normalizedEntry.slot && it.id != normalizedEntry.id }
            .toMutableList()
        schemes.add(normalizedEntry)

        val result = normalize(SchemeRegistry(current.activeSlot, schemes))
        writeAtomic(File(REGISTRY_FILE), toJson(result).toString(2))
        return result
    }

    fun remove(slot: Int): SchemeRegistry {
        requireValidSlot(slot)
        val current = read()
        val result = normalize(
            SchemeRegistry(
                current.activeSlot,
                current.schemes.filter { it.slot != slot }
            )
        )
        writeAtomic(File(REGISTRY_FILE), toJson(result).toString(2))
        return result
    }

    fun find(slot: Int): SchemeEntry? {
        requireValidSlot(slot)
        return read().schemes.firstOrNull { it.slot == slot }
    }

    fun find(id: String): SchemeEntry? {
        val key = id.trim()
        if (key.isEmpty()) return null
        return read().schemes.firstOrNull { it.id == key }
    }

    fun active(): SchemeEntry? {
        val registry = read()
        if (registry.activeSlot == 0) return null
        return registry.schemes.firstOrNull {
            it.slot == registry.activeSlot && it.status == STATUS_ACTIVE
        }
    }

    fun nextFreeSlot(): Int? = nextFreeSlotIn(read())

    fun exportForAdb(registry: SchemeRegistry = read()) {
        try {
            val file = File(EXPORT_FILE)
            val bytes = toExportJson(normalize(registry)).toString(2).toByteArray(Charsets.UTF_8)
            runCatching { file.parentFile?.mkdirs() }.let { }
            val tmp = File(file.parentFile, "${file.name}.tmp.${System.nanoTime()}")
            val atomic = runCatching {
                FileOutputStream(tmp, false).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                val renamed = tmp.renameTo(file) || runCatching {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }.isSuccess
                if (!renamed) throw IOException("rename failed: ${file.absolutePath}")
                chmod0666(file)
                true
            }.onFailure {
                Log.d(TAG, "exportForAdb atomic write failed, falling back to truncate error=${it.message}")
                runCatching { tmp.delete() }.let { }
            }.getOrDefault(false)
            if (!atomic) {
                // Shared /data/local/tmp handoff dirs may be sticky or shell-owned.
                FileOutputStream(file, false).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                chmod0666(file)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "exportForAdb failed path=$EXPORT_FILE error=${t.message}", t)
        }
    }

    private fun emptyRegistry(): SchemeRegistry = SchemeRegistry(0, emptyList())

    private fun requireValidSlot(slot: Int) {
        require(slot in 1..MAX_SLOTS) { "INVALID_SLOT=$slot" }
    }

    private fun nextFreeSlotIn(registry: SchemeRegistry): Int? {
        val used = registry.schemes.map { it.slot }.toSet()
        for (slot in 1..MAX_SLOTS) {
            if (slot !in used) return slot
        }
        return null
    }

    private fun parseRegistry(obj: JSONObject): SchemeRegistry {
        val activeSlot = obj.optInt("activeSlot", 0)
        val array = obj.optJSONArray("schemes") ?: throw JSONException("missing schemes")
        val schemes = ArrayList<SchemeEntry>(array.length())

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val slot = item.optInt("slot", 0)
            if (slot !in 1..MAX_SLOTS) continue

            val id = item.optString("id", "").trim()
            if (id.isEmpty()) continue

            val defaultFstPair = TargetRuntime.current.defaultFstPair
            val fstArray = item.optJSONArray("fstPair")
            val fstPair = if (fstArray != null && fstArray.length() >= 2) {
                Pair(fstArray.optInt(0, defaultFstPair.first), fstArray.optInt(1, defaultFstPair.second))
            } else {
                Pair(
                    item.optInt("fst1", defaultFstPair.first),
                    item.optInt("fst2", defaultFstPair.second),
                )
            }

            val inputPaths = LinkedHashMap<String, String>()
            val paths = item.optJSONObject("inputPaths")
            if (paths != null) {
                val keys = paths.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    inputPaths[key] = paths.optString(key, "")
                }
            }

            schemes.add(
                SchemeEntry(
                    slot = slot,
                    id = id,
                    name = item.optString("name", ""),
                    version = item.optString("version", ""),
                    sourceSha256 = item.optString("sourceSha256", ""),
                    mode = item.optString("mode", MODE_BUILD),
                    fstPair = fstPair,
                    inputPaths = inputPaths,
                    outputPath = item.optString("outputPath", ""),
                    outputSha256 = item.optString("outputSha256", ""),
                    outputSize = item.optLong("outputSize", 0L),
                    sourceSize = item.optLong("sourceSize", 0L),
                    entryCount = item.optLong("entryCount", 0L),
                    createdAt = item.optLong("createdAt", 0L),
                    status = item.optString("status", STATUS_STANDBY),
                    format = item.optString("format", FormatIds.GENERIC),
                    builderAdapter = item.optString("builderAdapter", FormatIds.BUILDER_OKIM_3),
                    resources = parseIntList(item.optJSONArray("resources")),
                    tables = parseStringMap(item.optJSONObject("tables")),
                    targetIds = parseStringList(item.optJSONArray("targetIds")),
                    formatParams = parseStringMap(item.optJSONObject("formatParams")),
                )
            )
        }

        return normalize(SchemeRegistry(activeSlot, schemes))
    }

    private fun parseIntList(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        val result = ArrayList<Int>(array.length())
        for (i in 0 until array.length()) result.add(array.optInt(i))
        return result
    }

    private fun parseStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val value = array.optString(i, "").trim()
            if (value.isNotEmpty()) result.add(value)
        }
        return result
    }

    private fun parseStringMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next().trim()
            if (key.isNotEmpty()) result[key] = obj.optString(key, "")
        }
        return result
    }

    private fun normalize(registry: SchemeRegistry): SchemeRegistry {
        val bySlot = LinkedHashMap<Int, SchemeEntry>()
        val usedIds = HashSet<String>()

        for (candidate in registry.schemes) {
            if (bySlot.size >= MAX_SLOTS) break
            val slot = candidate.slot
            if (slot !in 1..MAX_SLOTS || bySlot.containsKey(slot)) continue

            val id = candidate.id.trim()
            if (id.isEmpty() || !usedIds.add(id)) continue

            bySlot[slot] = normalizeEntry(candidate.copy(id = id), slot)
        }

        val schemes = bySlot.entries.sortedBy { it.key }.map { it.value }
        var activeSlot = registry.activeSlot
        if (activeSlot !in 1..MAX_SLOTS) {
            activeSlot = 0
        } else {
            val target = schemes.firstOrNull { it.slot == activeSlot }
            if (target == null || target.status != STATUS_ACTIVE) activeSlot = 0
        }

        return SchemeRegistry(activeSlot, schemes)
    }

    private fun normalizeEntry(entry: SchemeEntry, slot: Int): SchemeEntry {
        val mode = normalizeMode(entry.mode)
        return entry.copy(
            slot = slot,
            id = entry.id.trim(),
            name = entry.name.trim(),
            version = entry.version.trim(),
            sourceSha256 = entry.sourceSha256.trim(),
            mode = mode,
            fstPair = entry.fstPair,
            inputPaths = normalizeInputPaths(slot, entry.inputPaths, mode),
            outputPath = normalizeOutputPath(slot, entry.outputPath),
            outputSha256 = entry.outputSha256.trim(),
            outputSize = maxOf(0L, entry.outputSize),
            createdAt = maxOf(0L, entry.createdAt),
            status = normalizeStatus(entry.status),
            format = entry.format.trim().ifEmpty { FormatIds.GENERIC },
            builderAdapter = entry.builderAdapter.trim().ifEmpty { FormatIds.BUILDER_OKIM_3 },
            resources = entry.resources.toList(),
            tables = entry.tables.mapValues { it.value.trim() },
            targetIds = entry.targetIds.map { it.trim() }.filter { it.isNotEmpty() },
            formatParams = entry.formatParams.mapValues { it.value.trim() },
        )
    }

    private fun normalizeMode(mode: String): String = when {
        mode.trim().equals(MODE_PREBUILT, ignoreCase = true) -> MODE_PREBUILT
        else -> MODE_BUILD
    }

    private fun normalizeStatus(status: String): String = when {
        status.trim().equals(STATUS_ACTIVE, ignoreCase = true) -> STATUS_ACTIVE
        status.trim().equals(STATUS_FAILED, ignoreCase = true) -> STATUS_FAILED
        status.trim().equals(STATUS_STANDBY, ignoreCase = true) -> STATUS_STANDBY
        else -> STATUS_STANDBY
    }

    private fun normalizeOutputPath(slot: Int, outputPath: String): String {
        val path = outputPath.trim()
        if (path.isEmpty()) return "${slotDir(slot)}/${TargetRuntime.current.stagingName}"
        if (path.contains('/') || path.contains('\\')) return path
        return "${slotDir(slot)}/$path"
    }

    private fun normalizeInputPaths(
        slot: Int,
        inputPaths: Map<String, String>,
        mode: String
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((rawKey, rawValue) in inputPaths) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val value = rawValue.trim()
            if (value.isEmpty() && key !in TABLE_KEYS) continue

            val resolved = resolveInputPath(slot, key, value)
            if (resolved.isNotEmpty()) result[key] = resolved
        }
        if (result.isEmpty() && mode == MODE_BUILD) {
            result[PRIMARY_TABLE_KEY] = "${slotDir(slot)}/tables/$PRIMARY_TABLE_KEY.txt"
        }
        return result
    }

    private fun resolveInputPath(slot: Int, key: String, value: String): String {
        if (value.isEmpty()) return "${slotDir(slot)}/tables/$key.txt"
        if (value.contains('/') || value.contains('\\')) return value

        val fileName = if (key in TABLE_KEYS && !value.endsWith(".txt", ignoreCase = true)) {
            "$value.txt"
        } else {
            value
        }
        return "${slotDir(slot)}/tables/$fileName"
    }

    /** registry.json: legacy keys plus generic SchemeEntry fields for lossless read/write. */
    private fun toJson(registry: SchemeRegistry): JSONObject = JSONObject().apply {
        put("activeSlot", registry.activeSlot)
        put("schemes", JSONArray().apply {
            for (entry in registry.schemes) put(toJson(entry))
        })
    }

    private fun toJson(entry: SchemeEntry): JSONObject = toLegacyJson(entry).apply {
        putGenericFields(entry)
    }

    /** Legacy schemes array item for -export and legacy registry consumers. */
    private fun toLegacyJson(entry: SchemeEntry): JSONObject = JSONObject().apply {
        put("slot", entry.slot)
        put("id", entry.id)
        put("name", entry.name)
        put("version", entry.version)
        put("sourceSha256", entry.sourceSha256)
        put("mode", entry.mode)
        put("fstPair", JSONArray().put(entry.fstPair.first).put(entry.fstPair.second))
        put("inputPaths", JSONObject().apply {
            for ((key, value) in entry.inputPaths) put(key, value)
        })
        put("outputPath", entry.outputPath)
        put("outputSha256", entry.outputSha256)
        put("outputSize", entry.outputSize)
        put("sourceSize", entry.sourceSize)
        put("entryCount", entry.entryCount)
        put("createdAt", entry.createdAt)
        put("status", entry.status)
    }

    private fun JSONObject.putGenericFields(entry: SchemeEntry): JSONObject = apply {
        put("format", entry.format)
        put("builderAdapter", entry.builderAdapter)
        put("resources", JSONArray().apply {
            for (value in entry.resources) put(value)
        })
        put("tables", JSONObject().apply {
            for ((key, value) in entry.tables) put(key, value)
        })
        put("targetIds", JSONArray().apply {
            for (value in entry.targetIds) put(value)
        })
        put("formatParams", JSONObject().apply {
            for ((key, value) in entry.formatParams) put(key, value)
        })
    }

    /** -export JSON: legacy schemes/activeSlot + generic formats/activeFormatId/capacity. */
    private fun toExportJson(registry: SchemeRegistry): JSONObject = JSONObject().apply {
        val activeEntry = registry.schemes.firstOrNull {
            it.slot == registry.activeSlot && it.status == STATUS_ACTIVE
        }
        put("format", FormatIds.GENERIC)
        put("capacity", CAPACITY)
        put("activeSlot", registry.activeSlot)
        put("activeFormatId", activeEntry?.id ?: "")
        put("schemes", JSONArray().apply {
            for (entry in registry.schemes) put(toLegacyJson(entry))
        })
        put("formats", JSONArray().apply {
            for (entry in registry.schemes) put(toFormatJson(entry))
        })
    }

    private fun toFormatJson(entry: SchemeEntry): JSONObject = JSONObject().apply {
        put("slot", entry.slot)
        put("id", entry.id)
        put("name", entry.name)
        put("version", entry.version)
        put("status", entry.status)
        putGenericFields(entry)
    }

    private fun writeAtomic(file: File, text: String) {
        registryCache = null
        val dir = file.parentFile ?: throw IOException("missing parent for ${file.absolutePath}")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("failed to create dir ${dir.absolutePath}")
        }

        val tmp = File(dir, "${file.name}.tmp")
        try {
            FileOutputStream(tmp, false).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                throw IOException("failed to rename ${tmp.absolutePath} -> ${file.absolutePath}")
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun deleteIfExists(file: File) {
        if (file.exists() && !file.delete()) {
            throw IOException("failed to delete ${file.absolutePath}")
        }
    }

    private fun backupOrDelete(file: File) {
        registryCache = null
        if (!file.exists()) return
        val parent = file.parentFile
        val backup = if (parent != null) {
            File(parent, "${file.name}.corrupt.${System.currentTimeMillis()}")
        } else {
            null
        }

        if (backup != null) {
            val moved = try {
                file.renameTo(backup)
            } catch (t: Throwable) {
                Log.w(TAG, "corrupt backup rename failed path=${file.absolutePath} error=${t.message}", t)
                false
            }
            if (moved) return

            var copied = false
            try {
                FileOutputStream(backup, false).use { out ->
                    out.write(file.readBytes())
                    out.flush()
                    out.fd.sync()
                }
                copied = true
            } catch (t: Throwable) {
                Log.w(TAG, "corrupt backup copy failed path=${file.absolutePath} error=${t.message}", t)
            }
            if (!copied) {
                Log.e(TAG, "corrupt registry backup failed, preserving original path=${file.absolutePath}")
                return
            }
        }

        if (file.exists() && !file.delete()) {
            Log.w(TAG, "corrupt registry delete failed path=${file.absolutePath}")
        }
    }

    private fun chmod0666(file: File) {
        var process: Process? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("chmod", "0666", file.absolutePath))
            val code = process.waitFor()
            if (code != 0) {
                Log.w(TAG, "chmod failed path=${file.absolutePath} code=$code")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "chmod failed path=${file.absolutePath} error=${t.message}", t)
        } finally {
            process?.destroy()
        }
    }
}
