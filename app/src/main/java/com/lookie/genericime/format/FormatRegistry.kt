package com.lookie.genericime.format

import com.lookie.genericime.compat.KeyboardProfile
import com.lookie.genericime.schema.SchemaState
import com.lookie.genericime.util.DigestUtil
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32

internal object FormatRegistry {
    private val SAFE_ROLE = Regex("^[a-z][a-z0-9_-]{0,31}$")
    private const val OWBD_MIN_SIZE = 0x108L
    private const val OWBD_TRAILER_SIZE = 8
    private const val STREAM_BUFFER = 64 * 1024
    private const val CRC_MASK = 0xFFFFFFFFL

    fun normalizeRole(raw: String): String {
        val key = raw.trim().lowercase(Locale.US)
        return FormatIds.ROLE_ALIASES[key] ?: key.takeIf { SAFE_ROLE.matches(it) }
            ?: throw IllegalArgumentException("BAD_ROLE=$raw")
    }

    fun validator(id: String): DictionaryFormatValidator = when (id) {
        FormatIds.VALIDATOR_OWBD -> OwbdFormatValidator
        else -> throw IllegalArgumentException("UNKNOWN_FORMAT_VALIDATOR=$id")
    }

    /** Streaming OWBD validation combined with SHA-256, avoiding a large ByteArray. */
    fun validateAndSha256(id: String, file: File): Pair<Boolean, String> {
        if (id != FormatIds.VALIDATOR_OWBD) {
            throw IllegalArgumentException("UNKNOWN_FORMAT_VALIDATOR=$id")
        }
        return validateOwbdAndSha256(file)
    }

    fun isValidFile(id: String, file: File): Boolean = validateAndSha256(id, file).first

    private fun validateOwbdAndSha256(file: File): Pair<Boolean, String> {
        if (!file.isFile) return false to ""
        val length = file.length()
        if (length < OWBD_MIN_SIZE || (length and 3L) != 0L) {
            return false to DigestUtil.sha256Hex(file)
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(STREAM_BUFFER)
        val header = ByteArray(4)
        val trailer = ByteArray(OWBD_TRAILER_SIZE)
        return try {
            var readTotal = 0L
            val bodyEnd = length - OWBD_TRAILER_SIZE
            file.inputStream().use { input ->
                readFully(input, header, 4)
                readTotal += 4
                digest.update(header)
                crc.update(header)
                while (readTotal < bodyEnd) {
                    val want = minOf(buffer.size.toLong(), bodyEnd - readTotal).toInt()
                    val read = input.read(buffer, 0, want)
                    if (read < 0) throw IOException("unexpected EOF: ${file.absolutePath}")
                    digest.update(buffer, 0, read)
                    crc.update(buffer, 0, read)
                    readTotal += read
                }
                readFully(input, trailer, OWBD_TRAILER_SIZE)
                digest.update(trailer)
            }
            val headerMagic = String(header, Charsets.US_ASCII)
            val tailMagic = String(trailer, 0, 4, Charsets.US_ASCII)
            val storedCrc = ((trailer[4].toLong() and 0xFFL) or
                ((trailer[5].toLong() and 0xFFL) shl 8) or
                ((trailer[6].toLong() and 0xFFL) shl 16) or
                ((trailer[7].toLong() and 0xFFL) shl 24)) and CRC_MASK
            val computed = crc.value and CRC_MASK
            val valid = headerMagic == "OWBD" &&
                (tailMagic == "OTLN" || tailMagic == "OTNL") &&
                (storedCrc == computed || storedCrc == (computed xor CRC_MASK))
            valid to hex(digest.digest())
        } catch (_: IOException) {
            false to ""
        }
    }

    private fun readFully(input: java.io.InputStream, target: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val read = input.read(target, offset, count - offset)
            if (read < 0) throw IOException("unexpected EOF")
            offset += read
        }
    }

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef".toCharArray()
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }

    fun textParser(id: String): TextTableParser = when (id) {
        FormatIds.TEXT_BAIDU -> BaiduTextTableParser
        FormatIds.TEXT_CANONICAL -> CanonicalTextTableParser
        else -> throw IllegalArgumentException("UNKNOWN_TEXT_FORMAT=$id")
    }

    fun builder(id: String): BuilderAdapter = when (id) {
        FormatIds.BUILDER_OKIM_3 -> OkimWubiBuilderAdapter
        else -> throw IllegalArgumentException("UNKNOWN_BUILDER_ADAPTER=$id")
    }

    fun parseManifest(json: JSONObject, profile: KeyboardProfile): ImportManifest {
        val format = json.optString("format").trim()
        return when {
            format == FormatIds.GENERIC -> GenericV1ManifestAdapter.adapt(json, profile)
            FormatIds.isLegacyFormat(format) -> LegacyV1ManifestAdapter.adapt(json, profile)
            else -> throw IllegalArgumentException("BAD_FORMAT=$format")
        }
    }

    fun targets(ids: List<String>, profile: KeyboardProfile): List<ResolvedTarget> {
        val dictionaryNames = profile.dictionaryNames.toList()
        return ids.map { raw ->
            val id = FormatIds.TARGET_ALIASES[raw.trim()] ?: throw IllegalArgumentException("BAD_TARGET=$raw")
            val name = when (id) {
                FormatIds.TARGET_PRIMARY -> dictionaryNames.getOrNull(0)
                FormatIds.TARGET_SECONDARY -> dictionaryNames.getOrNull(1)
                else -> raw.trim().removePrefix("dictionary/")
            } ?: throw IllegalArgumentException("BAD_TARGET=$raw")
            require(name in dictionaryNames) { "BAD_TARGET=$raw" }
            ResolvedTarget(id, "${profile.resourcesDir}/$name", backup = true, required = true)
        }.distinctBy { it.path }
    }

    fun defaultPlan(profile: KeyboardProfile, source: File?, output: File): FormatBuildPlan {
        val builder = builder(profile.builderAdapter)
        val tables = if (source != null) mapOf(FormatIds.ROLE_PRIMARY to source) else emptyMap()
        val inputs = if (source != null) List(builder.inputCount) { source } else emptyList()
        return FormatBuildPlan(
            format = profile.formatId,
            builderAdapter = builder.id,
            inputs = inputs,
            resources = profile.defaultBuilderResources,
            output = output,
            targets = targets(profile.targetIds, profile),
            tables = tables.mapValues { it.value.path },
            legacyInputPaths = legacyInputPaths(tables, profile),
            targetIds = profile.targetIds,
            formatParams = profile.formatParams,
        )
    }

    fun plan(
        manifest: ImportManifest,
        tableFiles: Map<String, File>,
        output: File,
        profile: KeyboardProfile,
    ): FormatBuildPlan {
        val spec = manifest.builder ?: throw IllegalArgumentException("MISSING_BUILDER")
        val builder = builder(spec.adapter)
        val inputs = builder.resolveInputs(tableFiles, spec)
        val resources = spec.resources.ifEmpty { profile.defaultBuilderResources }
        require(resources.size == builder.resourceCount) { "BUILDER_RESOURCE_COUNT=${resources.size}" }
        val targetIds = manifest.targets.map { it.id }.ifEmpty { profile.targetIds }
        return FormatBuildPlan(
            format = manifest.format,
            builderAdapter = builder.id,
            inputs = inputs,
            resources = resources,
            output = output,
            targets = targets(targetIds, profile),
            tables = tableFiles.mapValues { it.value.path },
            legacyInputPaths = legacyInputPaths(tableFiles, profile),
            targetIds = targetIds,
            formatParams = profile.formatParams + mapOf(
                "inputMode" to manifest.inputMode.lowercase(Locale.US),
                "sourceFormat" to (manifest.tables.firstOrNull()?.sourceFormat ?: FormatIds.TEXT_CANONICAL),
            ),
        )
    }

    fun planFromState(state: SchemaState, profile: KeyboardProfile, output: File): FormatBuildPlan {
        val builder = builder(state.builderAdapter.ifBlank { profile.builderAdapter })
        val tableFiles = LinkedHashMap<String, File>()
        if (state.tables.isNotEmpty()) {
            state.tables.forEach { (role, path) ->
                val canonical = normalizeRole(role)
                tableFiles[canonical] = File(path)
            }
        } else {
            state.inputPaths.forEach { (key, path) ->
                val canonical = FormatIds.ROLE_ALIASES[key.lowercase(Locale.US)] ?: return@forEach
                tableFiles[canonical] = File(path)
            }
        }
        val spec = BuilderDecl(
            adapter = builder.id,
            inputs = profile.tableRoles,
            inputMode = state.formatParams["inputMode"] ?: "ordered",
            padWithFirst = true,
            resources = state.resources.ifEmpty { listOf(state.fstPair.first, state.fstPair.second) },
        )
        val inputs = builder.resolveInputs(tableFiles, spec)
        val resources = spec.resources
        require(resources.size == builder.resourceCount) { "BUILDER_RESOURCE_COUNT=${resources.size}" }
        val targetIds = state.targetIds.ifEmpty {
            state.targets.mapNotNull { FormatIds.TARGET_ALIASES[it] }
        }.ifEmpty { profile.targetIds }
        return FormatBuildPlan(
            format = state.format.ifBlank { profile.formatId },
            builderAdapter = builder.id,
            inputs = inputs,
            resources = resources,
            output = output,
            targets = targets(targetIds, profile),
            tables = tableFiles.mapValues { it.value.path },
            legacyInputPaths = legacyInputPaths(tableFiles, profile),
            targetIds = targetIds,
            formatParams = profile.formatParams + state.formatParams,
        )
    }

    fun legacyInputPaths(tables: Map<String, File>, profile: KeyboardProfile): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        tables.forEach { (role, file) ->
            val legacyKey = profile.legacyTableKeys[role] ?: role
            result[legacyKey] = file.path
        }
        return result
    }
}
