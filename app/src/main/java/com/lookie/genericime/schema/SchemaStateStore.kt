package com.lookie.genericime.schema

import android.util.Log
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.format.FormatIds
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

@Serializable
data class SchemaState(
    val schemaId: String,
    val version: String = "",
    val sourceSha256: String = "",
    val mode: String = "",
    val fstPair: Pair<Int, Int> = 3 to 4,
    val inputPaths: Map<String, String> = emptyMap(),
    val outputPath: String = "",
    val outputSha256: String = "",
    val outputSize: Long = 0L,
    val targets: List<String> = emptyList(),
    val status: String = "pending",
    val message: String = "",
    val updatedAt: Long = 0L,
    val format: String = FormatIds.GENERIC,
    val builderAdapter: String = FormatIds.BUILDER_OKIM_3,
    val resources: List<Int> = emptyList(),
    val tables: Map<String, String> = emptyMap(),
    val targetIds: List<String> = emptyList(),
    val formatParams: Map<String, String> = emptyMap(),
)

/** 用 kotlinx.serialization 落盘导入状态，写入采用 temp + rename 原子替换。 */
object SchemaStateStore {
    val STATE_FILE: String get() = TargetRuntime.current.stateFile

    const val STATUS_PENDING = "pending"
    const val STATUS_STAGED = "staged"
    const val STATUS_ACTIVE = "active"
    const val STATUS_FAILED = "failed"

    private val stateJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun read(): SchemaState? = readFrom(File(STATE_FILE))

    fun write(state: SchemaState) = writeTo(File(STATE_FILE), state)

    fun clear() {
        val file = File(STATE_FILE)
        val parent = file.parentFile
        if (parent != null) {
            val tmp = File(parent, "${file.name}.tmp")
            if (tmp.exists() && !tmp.delete()) {
                throw IOException("failed to delete temp file: ${tmp.absolutePath}")
            }
        }
        if (file.exists() && !file.delete()) {
            throw IOException("failed to delete state file: ${file.absolutePath}")
        }
    }

    internal fun readFrom(file: File): SchemaState? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            Log.w("GenericIme", "state read failed path=${file.absolutePath} error=${e.message}")
            return null
        }
        return try {
            val root = stateJson.parseToJsonElement(text).jsonObject
            val normalized = normalizeLegacyFstPair(root)
            stateJson.decodeFromJsonElement(SchemaState.serializer(), normalized)
        } catch (e: SerializationException) {
            Log.w("GenericIme", "corrupt state path=${file.absolutePath} error=${e.message}")
            backupCorrupt(file)
            null
        } catch (e: IllegalArgumentException) {
            Log.w("GenericIme", "corrupt state path=${file.absolutePath} error=${e.message}")
            backupCorrupt(file)
            null
        }
    }

    private fun backupCorrupt(file: File) {
        val parent = file.parentFile ?: return
        val backup = File(parent, "${file.name}.corrupt.${System.currentTimeMillis()}")
        val moved = runCatching { file.renameTo(backup) }.getOrDefault(false)
        if (!moved) {
            Log.w("GenericIme", "corrupt state backup failed, preserving original path=${file.absolutePath}")
        }
    }

    internal fun writeTo(file: File, state: SchemaState) {
        val dir = file.parentFile ?: throw IOException("state file has no parent: ${file.absolutePath}")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("failed to create state dir: ${dir.absolutePath}")
        }
        val tmp = File(dir, "${file.name}.tmp")
        val text = stateJson.encodeToString(SchemaState.serializer(), state)
        try {
            FileOutputStream(tmp, false).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                throw IOException("rename failed: ${tmp.absolutePath} -> ${file.absolutePath}")
            }
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    /** Older state files used flat fst1/fst2 fields instead of the fstPair array. */
    private fun normalizeLegacyFstPair(root: JsonObject): JsonObject {
        if ("fstPair" in root) return root
        val fst1 = root["fst1"]?.jsonPrimitive?.content?.toIntOrNull() ?: 3
        val fst2 = root["fst2"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4
        return JsonObject(root.toMap() + ("fstPair" to buildJsonArray {
            add(JsonPrimitive(fst1))
            add(JsonPrimitive(fst2))
        }))
    }
}
