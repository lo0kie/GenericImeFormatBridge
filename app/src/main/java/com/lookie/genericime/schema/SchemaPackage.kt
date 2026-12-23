package com.lookie.genericime.schema

import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.format.DictionaryFormatValidator
import com.lookie.genericime.format.FormatIds
import com.lookie.genericime.format.FormatRegistry
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

private const val INTERNAL_MANIFEST = "manifest.json"
private const val INTERNAL_CHECKSUMS = "checksums.sha256"
private const val TABLES_PREFIX = "tables/"
private const val PREBUILT_PREFIX = "prebuilt/"

private const val MAX_ENTRIES = 512
private const val MAX_FILE_SIZE = 32L * 1024 * 1024
private const val MAX_TOTAL_SIZE = 64L * 1024 * 1024
private const val MAX_COMPRESSION_RATIO = 100L
private const val MIN_RATIO_EXEMPT_SIZE = 4096L

private val DIRECTORY_WHITELIST = setOf("tables/", "prebuilt/")
private val CHECKSUM_LINE = Regex("^([0-9a-fA-F]{64})[ \\t]+\\*?(.+)$")
private val HEX64 = Regex("^[0-9a-fA-F]{64}$")
private val DRIVE_PREFIX = Regex("^[A-Za-z]:")

data class Output(
    val path: String,
    val sha256: String? = null,
    val crc32: Long? = null,
    val size: Long? = null,
)

data class Activation(
    val targets: List<String>,
    val backup: Boolean = true,
)

/** Legacy manifest view; generic fields are carried by [SchemeContent] and [FormatRegistry]. */
data class SchemeManifest(
    val format: String,
    val schemaId: String,
    val version: String,
    val targetPackage: String,
    val mode: String,
    val slots: Map<String, String>,
    val mirrorSingle: Boolean,
    val fstPair: Pair<Int, Int>,
    val output: Output?,
    val activation: Activation?,
    val builderAdapter: String = FormatIds.BUILDER_OKIM_3,
    val resources: List<Int> = emptyList(),
    val targetIds: List<String> = emptyList(),
    val formatParams: Map<String, String> = emptyMap(),
)

data class SchemeContent(
    val manifest: SchemeManifest,
    /** Decoded table text: canonical role keys for ime.schema/1, legacy slot keys for ime.schema/0 (and neutral *.schema/1 aliases). */
    val tables: Map<String, String>,
    val prebuilt: ByteArray?,
    val checksums: Map<String, String>,
    val format: String = FormatIds.GENERIC,
    val builderAdapter: String = FormatIds.BUILDER_OKIM_3,
    val resources: List<Int> = emptyList(),
    /** Canonical role -> zip table path. */
    val tablePaths: Map<String, String> = emptyMap(),
    val targetIds: List<String> = emptyList(),
    val formatParams: Map<String, String> = emptyMap(),
    /** Decoded table text keyed by profile legacy slot aliases. */
    val legacyTables: Map<String, String> = emptyMap(),
    /** Original manifest JSON, preserved for format-specific plan resolution. */
    val manifestJson: String = "",
    /** Already-parsed manifest (avoids parsing the same JSON a second time in the coordinator). */
    val parsedManifest: Any? = null,
)

/** 顶层入口，等价于 [SchemaPackage.parseAndVerify]。 */
fun parseAndVerify(bytes: ByteArray): SchemeContent = SchemaPackage.parseAndVerify(bytes)

/** 顶层入口，等价于 [SchemaPackage.parseAndVerify]。 */
fun parseAndVerify(file: File): SchemeContent = SchemaPackage.parseAndVerify(file)

object SchemaPackage {
    const val FORMAT = FormatIds.GENERIC
    val LEGACY_FORMAT: String get() = TargetRuntime.current.legacyFormatId
    val TARGET_PACKAGE: String get() = TargetRuntime.current.targetPackage
    const val MANIFEST_PATH = INTERNAL_MANIFEST
    const val CHECKSUMS_PATH = INTERNAL_CHECKSUMS
    val DEFAULT_TABLE: String
        get() {
            val profile = TargetRuntime.current
            val key = profile.legacyTableKeys[profile.defaultTableRole] ?: profile.defaultTableRole
            return "$TABLES_PREFIX$key.txt"
        }
    val DEFAULT_PREBUILT: String get() = "$PREBUILT_PREFIX${TargetRuntime.current.stagingName}"
    val DEFAULT_TARGETS: List<String> get() = TargetRuntime.current.dictionaryNames.toList()

    fun sha256(bytes: ByteArray): String = sha256Hex(bytes)

    fun parseAndVerify(file: File): SchemeContent = parseAndVerify(file.readBytes())

    fun parseAndVerify(bytes: ByteArray): SchemeContent {
        require(bytes.size <= MAX_TOTAL_SIZE) { "ZIP_TOO_LARGE" }

        val entries = LinkedHashMap<String, ByteArray>()
        val seenNames = HashSet<String>()
        val symlinkNames = findCentralSymlinkEntries(bytes)
        var totalUncompressed = 0L

        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry: ZipEntry = zis.nextEntry ?: break
                require(seenNames.add(entry.name)) { "DUPLICATE_ENTRY=${entry.name}" }
                require(entries.size < MAX_ENTRIES) { "TOO_MANY_ENTRIES" }
                val path = validateEntryPath(entry, symlinkNames)
                if (entry.isDirectory) {
                    require(path in DIRECTORY_WHITELIST) { "BAD_DIRECTORY=${entry.name}" }
                    zis.closeEntry()
                    continue
                }
                val data = readBounded(zis, (MAX_FILE_SIZE + 1).toInt())
                zis.closeEntry()
                require(data.size <= MAX_FILE_SIZE) { "FILE_TOO_LARGE=$path" }
                totalUncompressed += data.size
                require(totalUncompressed <= MAX_TOTAL_SIZE) { "TOTAL_TOO_LARGE" }
                val compressed = entry.compressedSize
                val uncompressed = entry.size
                if (compressed > 0L && uncompressed >= MIN_RATIO_EXEMPT_SIZE &&
                    uncompressed > compressed * MAX_COMPRESSION_RATIO
                ) {
                    throw IllegalArgumentException("COMPRESSION_RATIO_TOO_HIGH=$path")
                }
                entries[path] = data
            }
        }

        val checksums = verifyChecksums(entries)
        val manifestText = decodeUtf8(
            entries[INTERNAL_MANIFEST] ?: throw IllegalArgumentException("MISSING_MANIFEST")
        )
        val manifestObj = try {
            JSONObject(manifestText)
        } catch (e: JSONException) {
            throw IllegalArgumentException("BAD_MANIFEST_JSON", e)
        }

        val profile = TargetRuntime.current
        val imported = FormatRegistry.parseManifest(
            prepareManifestForRegistry(manifestObj, profile),
            profile,
        )
        val validator = FormatRegistry.validator(profile.outputFormat)

        val formatTag = manifestObj.optString("format").trim()
        require(formatTag == profile.formatId || formatTag == profile.legacyFormatId) {
            "BAD_FORMAT=$formatTag"
        }
        val schemaId = imported.schemaId.trim()
        require(schemaId.isNotEmpty()) { "MISSING_SCHEMA_ID" }
        val version = jsonString(manifestObj, "version")
            ?: throw IllegalArgumentException("MISSING_VERSION")
        val targetPackage = imported.targetPackage.trim()
        if (targetPackage.isNotEmpty()) {
            require(targetPackage == TARGET_PACKAGE) { "BAD_TARGET_PACKAGE=$targetPackage" }
        }
        val mode = imported.mode.trim()
        require(mode == "build" || mode == "prebuilt") { "BAD_MODE=$mode" }

        val mirrorSingle = manifestObj.optBoolean("mirrorSingle", false) ||
            imported.inputMode.lowercase(Locale.US).let { it == "mirror" || it == "mirrorsingle" }
        val resources = resolveResources(imported.legacyFstPair, imported.builder?.resources, profile)
        val fstPair = Pair(resources[0], resources[1])
        val slots = buildSlots(imported, mirrorSingle, mode == "build", entries, profile)
        val tablePaths = LinkedHashMap<String, String>()
        for (decl in imported.tables) tablePaths[decl.role] = decl.path
        val decoded = decodeTables(imported, mirrorSingle, mode == "build", entries, profile)

        val output = parseOutput(manifestObj, entries, validator)
        val prebuiltPath = imported.artifact?.path?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: manifestObj.optJSONObject("output")?.optString("path")?.trim()?.takeIf { it.isNotEmpty() }
            ?: entries.keys.firstOrNull { it.startsWith(PREBUILT_PREFIX) }
        val prebuilt = prebuiltPath?.let { entries[it] }
        if (mode == "prebuilt") {
            require(prebuilt != null) { "MISSING_PREBUILT" }
            if (output != null) require(output.path == prebuiltPath) { "BAD_OUTPUT_PATH=${output.path}" }
            require(validator.isValid(prebuilt)) { "INVALID_OWBD" }
        }

        val activation = parseActivation(manifestObj)
        val targetIds = imported.targets.map { it.id }.ifEmpty { profile.targetIds }
        val formatParams = profile.formatParams + mapOf(
            "inputMode" to imported.inputMode.lowercase(Locale.US),
            "sourceFormat" to (imported.tables.firstOrNull()?.sourceFormat ?: FormatIds.TEXT_CANONICAL),
        )
        val builderAdapter = imported.builder?.adapter ?: profile.builderAdapter
        val genericTables = if (formatTag == profile.legacyFormatId) decoded.legacy else decoded.canonical
        val manifest = SchemeManifest(
            format = formatTag,
            schemaId = schemaId,
            version = version,
            targetPackage = targetPackage,
            mode = mode,
            slots = slots,
            mirrorSingle = mirrorSingle,
            fstPair = fstPair,
            output = output,
            activation = activation,
            builderAdapter = builderAdapter,
            resources = resources,
            targetIds = targetIds,
            formatParams = formatParams,
        )
        return SchemeContent(
            manifest = manifest,
            tables = genericTables,
            prebuilt = prebuilt,
            checksums = checksums,
            format = imported.format,
            builderAdapter = builderAdapter,
            resources = resources,
            tablePaths = tablePaths,
            targetIds = targetIds,
            formatParams = formatParams,
            legacyTables = decoded.legacy,
            manifestJson = manifestText,
            parsedManifest = imported,
        )
    }

    private data class DecodedTables(
        val canonical: Map<String, String>,
        val legacy: Map<String, String>,
    )

    private fun resolveResources(
        legacyPair: Pair<Int, Int>?,
        declared: List<Int>?,
        profile: com.lookie.genericime.compat.KeyboardProfile,
    ): List<Int> {
        if (legacyPair != null) return listOf(legacyPair.first, legacyPair.second)
        if (declared != null && declared.size >= profile.defaultBuilderResources.size) {
            return declared.take(profile.defaultBuilderResources.size)
        }
        return profile.defaultBuilderResources
    }

    private fun legacyKeyFor(
        role: String,
        imported: com.lookie.genericime.format.ImportManifest,
        profile: com.lookie.genericime.compat.KeyboardProfile,
    ): String = profile.legacyTableKeys[role]
        ?: imported.legacySlots[role]
        ?: role

    /**
     * Legacy activation entries may carry resource filenames or path prefixes.
     * Normalize them to registry target IDs before delegating manifest parsing.
     */
    private fun prepareManifestForRegistry(
        obj: JSONObject,
        profile: com.lookie.genericime.compat.KeyboardProfile,
    ): JSONObject {
        val activation = obj.optJSONObject("activation") ?: return obj
        val rawTargets = activation.optJSONArray("targets") ?: return obj
        val normalized = JSONArray()
        for (i in 0 until rawTargets.length()) {
            val raw = rawTargets.getString(i)
            val relative = raw.trim()
                .removePrefix("${profile.resourcesDir}/")
                .removePrefix("files/resources/")
            val targetId = FormatIds.TARGET_ALIASES[relative]
                ?: profile.legacyTargetIds[relative]
                ?: throw IllegalArgumentException("BAD_ACTIVATION_TARGET=$raw")
            normalized.put(targetId)
        }
        // Mutate the freshly parsed manifest in place; the old JSONObject(obj.toString())
        // round-trip was a full deep copy of a JSON object used nowhere else.
        activation.put("targets", normalized)
        return obj
    }

    private fun buildSlots(
        imported: com.lookie.genericime.format.ImportManifest,
        mirrorSingle: Boolean,
        requirePresent: Boolean,
        entries: Map<String, ByteArray>,
        profile: com.lookie.genericime.compat.KeyboardProfile,
    ): Map<String, String> {
        val slots = LinkedHashMap<String, String>()
        val byRole = LinkedHashMap<String, String>()
        for (decl in imported.tables) {
            val path = decl.path.trim()
            require(path.startsWith(TABLES_PREFIX) && path.count { it == '/' } == 1 &&
                path.endsWith(".txt") && (!requirePresent || !decl.required || entries.containsKey(path))
            ) { "BAD_SLOT_PATH=$path" }
            val key = legacyKeyFor(decl.role, imported, profile)
            require(!slots.containsKey(key)) { "DUPLICATE_SLOT=$key" }
            slots[key] = path
            byRole[decl.role] = path
        }
        if (mirrorSingle) {
            val seed = byRole[profile.defaultTableRole] ?: byRole.values.firstOrNull()
            if (seed != null) {
                for (role in profile.tableRoles) {
                    val key = legacyKeyFor(role, imported, profile)
                    byRole.putIfAbsent(role, seed)
                    slots.putIfAbsent(key, seed)
                }
            }
        }
        return slots
    }

    private fun decodeTables(
        imported: com.lookie.genericime.format.ImportManifest,
        mirrorSingle: Boolean,
        requirePresent: Boolean,
        entries: Map<String, ByteArray>,
        profile: com.lookie.genericime.compat.KeyboardProfile,
    ): DecodedTables {
        val canonical = LinkedHashMap<String, String>()
        val legacy = LinkedHashMap<String, String>()
        var seed: String? = null
        for (decl in imported.tables) {
            val raw = entries[decl.path]
            if (raw == null) {
                if (requirePresent && decl.required) {
                    throw IllegalArgumentException("BAD_SLOT_PATH=${decl.path}")
                }
                continue
            }
            val text = decodeUtf8(raw)
            canonical[decl.role] = text
            legacy[legacyKeyFor(decl.role, imported, profile)] = text
            if (decl.role == profile.defaultTableRole || seed == null) seed = text
        }
        if (mirrorSingle && seed != null) {
            for (role in profile.tableRoles) {
                canonical.putIfAbsent(role, seed)
                legacy.putIfAbsent(legacyKeyFor(role, imported, profile), seed)
            }
        }
        return DecodedTables(canonical, legacy)
    }

    private fun validateEntryPath(entry: ZipEntry, symlinkNames: Set<String>): String {
        val raw = entry.name
        require(raw.isNotEmpty()) { "EMPTY_ENTRY_NAME" }
        require(raw.indexOf('\\') < 0 && raw.indexOf('\u0000') < 0 && !raw.contains("//")) {
            "BAD_ENTRY=$raw"
        }
        require(!raw.startsWith("/") && !DRIVE_PREFIX.containsMatchIn(raw)) {
            "ABSOLUTE_ENTRY=$raw"
        }
        require(raw !in symlinkNames && (unixModeOf(entry) and 0xF000) != 0xA000) {
            "SYMLINK_ENTRY=$raw"
        }
        val segments = raw.split('/')
        for (segment in segments) {
            require(segment != ".." && segment != ".") { "TRAVERSAL_ENTRY=$raw" }
        }
        if (entry.isDirectory) {
            require(raw.endsWith("/")) { "BAD_DIRECTORY=$raw" }
            return segments.filter { it.isNotEmpty() }.joinToString("/") + "/"
        }
        require(!raw.endsWith("/")) { "BAD_ENTRY=$raw" }
        val normalized = segments.joinToString("/")
        val allowed = normalized == INTERNAL_MANIFEST || normalized == INTERNAL_CHECKSUMS ||
            (normalized.startsWith(TABLES_PREFIX) && normalized.count { it == '/' } == 1 && normalized.endsWith(".txt")) ||
            (normalized.startsWith(PREBUILT_PREFIX) && normalized.count { it == '/' } == 1 && normalized.endsWith(".bin"))
        require(allowed) { "PATH_NOT_ALLOWED=$raw" }
        return normalized
    }

    /**
     * Android 的 java.util.zip.ZipEntry 未公开 externalAttributes / unixMode，
     * 因此直接扫描 ZIP 中央目录（PK\x01\x02）external file attributes 高 16 位
     * 及 Info-ZIP 0x0003 扩展字段，识别 Unix S_IFLNK 符号链接条目。
     */
    private fun findCentralSymlinkEntries(bytes: ByteArray): Set<String> {
        val minEocd = maxOf(0, bytes.size - 65557)
        var eocd = -1
        for (i in bytes.size - 22 downTo minEocd) {
            if (u32(bytes, i) == 0x06054B50L) {
                eocd = i
                break
            }
        }
        if (eocd < 0) return emptySet()
        val totalEntries = u16(bytes, eocd + 10)
        val cdSize = u32(bytes, eocd + 12)
        val cdOffset = u32(bytes, eocd + 16)
        if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
            throw IllegalArgumentException("ZIP64_UNSUPPORTED")
        }
        val cdStart = cdOffset.toInt()
        val cdEnd = (cdOffset + cdSize).toInt()
        if (cdStart < 0 || cdEnd > bytes.size || cdEnd < cdStart) return emptySet()
        val symlinks = HashSet<String>()
        var pos = cdStart
        val count = minOf(totalEntries, MAX_ENTRIES + 1)
        for (i in 0 until count) {
            if (pos + 46 > cdEnd || u32(bytes, pos) != 0x02014B50L) break
            val madeBy = u16(bytes, pos + 4)
            val external = u32(bytes, pos + 38)
            val nameLen = u16(bytes, pos + 28)
            val extraLen = u16(bytes, pos + 30)
            val commentLen = u16(bytes, pos + 32)
            val nameStart = pos + 46
            val nextPos = nameStart + nameLen + extraLen + commentLen
            if (nextPos > cdEnd) break
            val name = String(bytes, nameStart, nameLen, Charsets.UTF_8)
            val mode = ((external ushr 16) and 0xFFFFL).toInt()
            val isUnix = (madeBy ushr 8) == 3
            val symlinkByMode = (isUnix || mode != 0) && (mode and 0xF000) == 0xA000
            if (symlinkByMode || hasSymlinkExtra(bytes, nameStart + nameLen, extraLen)) {
                symlinks.add(name)
            }
            pos = nextPos
        }
        return symlinks
    }

    /** 本地头 0x0003 扩展字段中的旧版 Unix mode（version 0）仅含 2 字节 mode。 */
    private fun unixModeOf(entry: ZipEntry): Int {
        val extra = entry.extra ?: return 0
        var pos = 0
        while (pos + 4 <= extra.size) {
            val id = u16(extra, pos)
            val size = u16(extra, pos + 2)
            if (pos + 4 + size > extra.size) break
            if (id == 0x0003 && size == 2) {
                return u16(extra, pos + 4)
            }
            pos += 4 + size
        }
        return 0
    }

    private fun hasSymlinkExtra(bytes: ByteArray, start: Int, length: Int): Boolean {
        var pos = start
        val end = start + length
        while (pos + 4 <= end) {
            val id = u16(bytes, pos)
            val size = u16(bytes, pos + 2)
            if (pos + 4 + size > end) break
            if (id == 0x0003 && size == 2 && (u16(bytes, pos + 4) and 0xF000) == 0xA000) {
                return true
            }
            pos += 4 + size
        }
        return false
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        u16(bytes, offset).toLong() or (u16(bytes, offset + 2).toLong() shl 16)

    private fun readBounded(zis: ZipInputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = zis.read(buf)
            if (n < 0) break
            require(out.size() + n <= limit) { "FILE_TOO_LARGE" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun verifyChecksums(entries: Map<String, ByteArray>): Map<String, String> {
        val raw = entries[INTERNAL_CHECKSUMS]
            ?: throw IllegalArgumentException("MISSING_CHECKSUMS")
        val checksums = LinkedHashMap<String, String>()
        for (line in decodeUtf8(raw).lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val match = CHECKSUM_LINE.matchEntire(trimmed)
                ?: throw IllegalArgumentException("BAD_CHECKSUM_LINE=$trimmed")
            val digest = match.groupValues[1].lowercase(Locale.US)
            val path = match.groupValues[2]
            require(path != INTERNAL_CHECKSUMS && entries.containsKey(path)) {
                "CHECKSUM_UNKNOWN_PATH=$path"
            }
            require(!checksums.containsKey(path)) { "CHECKSUM_DUPLICATE_PATH=$path" }
            require(sha256Hex(entries.getValue(path)) == digest) { "CHECKSUM_MISMATCH=$path" }
            checksums[path] = digest
        }
        for (path in entries.keys) {
            if (path != INTERNAL_CHECKSUMS) {
                require(checksums.containsKey(path)) { "CHECKSUM_MISSING=$path" }
            }
        }
        return checksums
    }

    private fun parseOutput(
        obj: JSONObject,
        entries: Map<String, ByteArray>,
        validator: DictionaryFormatValidator,
    ): Output? {
        val outObj = obj.optJSONObject("output") ?: return null
        val path = outObj.optString("path", DEFAULT_PREBUILT).trim()
        require(path.startsWith(PREBUILT_PREFIX) && entries.containsKey(path)) {
            "BAD_OUTPUT_PATH=$path"
        }
        val data = entries.getValue(path)
        val sha = outObj.optString("sha256").trim().lowercase(Locale.US).takeIf { it.isNotEmpty() }
        if (sha != null) {
            require(HEX64.matches(sha) && sha256Hex(data) == sha) { "OUTPUT_SHA256_MISMATCH" }
        }
        val size = if (outObj.isNull("size")) null else outObj.optLong("size", -1L).takeIf { it >= 0L }
        if (size != null) require(size == data.size.toLong()) { "OUTPUT_SIZE_MISMATCH" }
        val crc = if (outObj.isNull("crc32")) null else parseCrc32(outObj.get("crc32").toString())
        if (crc != null) {
            val computed = validator.crc32(data)
            require(crc == computed || crc == computed.xor(0xFFFFFFFFL)) {
                "OUTPUT_CRC32_MISMATCH"
            }
        }
        return Output(path, sha, crc, size)
    }

    private fun parseCrc32(text: String): Long {
        val trimmed = text.trim().removePrefix("0x").removePrefix("0X")
        val value = trimmed.toLongOrNull(16) ?: trimmed.toLongOrNull(10)
            ?: throw IllegalArgumentException("BAD_OUTPUT_CRC32=$text")
        require(value in 0L..0xFFFFFFFFL) { "BAD_OUTPUT_CRC32=$text" }
        return value
    }

    private fun parseActivation(obj: JSONObject): Activation {
        val actObj = obj.optJSONObject("activation")
        val array = actObj?.optJSONArray("targets")
        val targets = LinkedHashSet<String>()
        val profile = TargetRuntime.current
        if (array != null) {
            for (i in 0 until array.length()) {
                val raw = array.getString(i)
                val relative = raw.trim()
                    .removePrefix("${profile.resourcesDir}/")
                    .removePrefix("files/resources/")
                val resolved = FormatRegistry.targets(listOf(relative), profile).firstOrNull()
                    ?: throw IllegalArgumentException("BAD_ACTIVATION_TARGET=$raw")
                targets.add(resolved.path.substringAfterLast('/'))
            }
        }
        val finalTargets = if (targets.isEmpty()) DEFAULT_TARGETS else targets.toList()
        return Activation(finalTargets, actObj?.optBoolean("backup", true) ?: true)
    }

    private fun jsonString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key) || !obj.has(key)) return null
        return obj.get(key).toString().trim().takeIf { it.isNotEmpty() }
    }

    private fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException("INVALID_UTF8", e)
    }

    private fun sha256Hex(bytes: ByteArray): String = try {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        sb.toString()
    } catch (e: NoSuchAlgorithmException) {
        throw IllegalStateException("SHA-256 unavailable", e)
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
