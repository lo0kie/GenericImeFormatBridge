package com.lookie.genericime.format

import com.lookie.genericime.compat.KeyboardProfile
import com.lookie.genericime.core.NativeBridge
import com.lookie.genericime.schema.CodeTableTextImporter
import com.lookie.genericime.schema.OwbdValidator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal object OwbdFormatValidator : DictionaryFormatValidator {
    override val id = FormatIds.VALIDATOR_OWBD
    override fun isValid(bytes: ByteArray): Boolean = OwbdValidator.isValidOwbd(bytes)
    override fun crc32(bytes: ByteArray): Long = OwbdValidator.crc32(bytes)
}

internal object BaiduTextTableParser : TextTableParser {
    override val id = FormatIds.TEXT_BAIDU
    override fun convert(text: String): String = CodeTableTextImporter.convertToCanonicalTable(text)
}

internal object CanonicalTextTableParser : TextTableParser {
    override val id = FormatIds.TEXT_CANONICAL
    override fun convert(text: String): String {
        val normalized = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .joinToString("\n") { line ->
                val parts = line.split('\t', limit = 2)
                require(parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    "BAD_CANONICAL_TABLE_LINE"
                }
                "${parts[0].trim()}\t${parts[1].trim()}"
            }
        require(normalized.isNotEmpty()) { "EMPTY_TABLE" }
        return normalized + "\n"
    }
}

internal object OkimWubiBuilderAdapter : BuilderAdapter {
    override val id = FormatIds.BUILDER_OKIM_3
    override val inputCount = 3
    override val resourceCount = 2

    override fun resolveInputs(tables: Map<String, File>, spec: BuilderDecl): List<File> {
        require(tables.isNotEmpty()) { "BUILDER_NO_TABLES=$id" }
        val ordered = when (spec.inputMode.lowercase(Locale.US)) {
            "mirror", "mirrorsingle" -> {
                require(tables.size == 1) { "BUILDER_MIRROR_REQUIRES_ONE_TABLE=$id" }
                val only = tables.values.first()
                List(inputCount) { only }
            }
            "concat", "merge" -> {
                require(tables.isNotEmpty()) { "BUILDER_NO_TABLES=$id" }
                val lines = LinkedHashSet<String>()
                for (table in tables.values) {
                    table.readLines(Charsets.UTF_8).forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) lines.add(trimmed)
                    }
                }
                require(lines.isNotEmpty()) { "BUILDER_CONCAT_EMPTY=$id" }
                val merged = File.createTempFile("generic-merge-", ".txt", tables.values.first().parentFile)
                merged.deleteOnExit()
                merged.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
                List(inputCount) { merged }
            }
            "ordered", "order" -> {
                val orderedFiles = ArrayList<File>(inputCount)
                val first = tables[FormatIds.ROLE_PRIMARY] ?: tables.values.first()
                for (role in spec.inputs) {
                    val file = tables[role] ?: first.takeIf { spec.padWithFirst }
                    require(file != null) { "BUILDER_MISSING_INPUT=$role" }
                    orderedFiles.add(file)
                }
                orderedFiles
            }
            else -> throw IllegalArgumentException("BUILDER_INPUT_MODE=${spec.inputMode}")
        }
        require(ordered.size == inputCount) { "BUILDER_INPUT_COUNT=${ordered.size}" }
        require(ordered.all { it.isFile }) { "BUILDER_INPUT_NOT_FOUND=$id" }
        return ordered
    }

    override fun build(inputs: List<File>, output: File, resources: List<Int>): Int {
        require(inputs.size == inputCount) { "BUILDER_INPUT_COUNT=${inputs.size}" }
        require(resources.size == resourceCount) { "BUILDER_RESOURCE_COUNT=${resources.size}" }
        return NativeBridge.buildTables(
            inputs.map { it.path }.toTypedArray(),
            output.path,
            id,
            resources.toIntArray(),
        )
    }
}

internal object LegacyV1ManifestAdapter {
    fun adapt(json: JSONObject, profile: KeyboardProfile): ImportManifest {
        val format = json.optString("format").trim()
        require(FormatIds.isLegacyFormat(format)) { "BAD_FORMAT=$format" }
        val slotsObj = json.optJSONObject("slots") ?: throw IllegalArgumentException("MISSING_SLOTS")
        val tables = ArrayList<TableDecl>()
        val legacySlots = LinkedHashMap<String, String>()
        for (rawKey in slotsObj.keys()) {
            val role = FormatIds.ROLE_ALIASES[rawKey.lowercase(Locale.US)]
                ?: throw IllegalArgumentException("BAD_SLOT_KEY=$rawKey")
            val path = slotsObj.getString(rawKey).trim()
            require(path.startsWith("tables/") && path.count { it == '/' } == 1 && path.endsWith(".txt")) {
                "BAD_SLOT_PATH=$path"
            }
            require(tables.none { it.role == role }) { "DUPLICATE_SLOT=$role" }
            legacySlots[role] = rawKey
            tables.add(TableDecl(role, path, legacyKeys = setOf(rawKey)))
        }
        require(tables.any { it.role == FormatIds.ROLE_PRIMARY }) { "MISSING_PRIMARY_TABLE" }
        val fstPair = parseResources(json, profile)
        val mirrorSingle = json.optBoolean("mirrorSingle", false) && tables.size == 1
        val activation = json.optJSONObject("activation")
        val targets = ArrayList<TargetDecl>()
        val legacyTargets = ArrayList<String>()
        val rawTargets = activation?.optJSONArray("targets")
        if (rawTargets != null) {
            for (i in 0 until rawTargets.length()) {
                val raw = rawTargets.getString(i).trim()
                val id = FormatIds.TARGET_ALIASES[raw] ?: throw IllegalArgumentException("BAD_TARGET=$raw")
                legacyTargets.add(raw)
                targets.add(TargetDecl(id, activation.optBoolean("backup", true)))
            }
        } else {
            for (id in profile.targetIds) targets.add(TargetDecl(id))
        }
        val output = json.optJSONObject("output")?.let { out ->
            ArtifactDecl(
                path = out.optString("path", "prebuilt/${profile.stagingName}").trim(),
                sha256 = out.optString("sha256").trim().lowercase(Locale.US).takeIf { it.isNotEmpty() },
                crc32 = if (out.isNull("crc32")) null else out.optLong("crc32", -1L),
                size = if (out.isNull("size")) null else out.optLong("size", -1L).takeIf { it >= 0L },
            )
        }
        val schemaId = json.optString("schemaId").trim().ifEmpty { "schema-${json.optString("name")}" }
        return ImportManifest(
            format = FormatIds.GENERIC,
            schemaId = schemaId,
            name = json.optString("name", schemaId),
            version = json.optString("version", "1"),
            targetPackage = json.optString("targetPackage"),
            mode = json.optString("mode", "build"),
            tables = tables,
            builder = BuilderDecl(
                adapter = profile.builderAdapter,
                inputs = profile.tableRoles,
                inputMode = if (mirrorSingle) "mirror" else "ordered",
                padWithFirst = true,
                resources = fstPair.toList(),
            ),
            artifact = output,
            targets = targets,
            inputMode = if (mirrorSingle) "mirror" else "ordered",
            legacySlots = legacySlots,
            legacyTargets = legacyTargets,
            legacyFstPair = fstPair[0] to fstPair[1],
        )
    }

    private fun parseResources(json: JSONObject, profile: KeyboardProfile): List<Int> {
        val builder = json.optJSONObject("builder")
        val array = builder?.optJSONArray("fstPair") ?: json.optJSONArray("fstPair")
        if (array != null) {
            require(array.length() >= 2) { "BAD_FST_PAIR" }
            val first = array.getInt(0)
            val second = array.getInt(1)
            require(first > 0 && second > 0) { "BAD_FST_PAIR" }
            return listOf(first, second)
        }
        val obj = builder?.optJSONObject("fstPair") ?: json.optJSONObject("fstPair")
        if (obj != null) {
            val first = obj.optInt("fst1", obj.optInt("first", -1))
            val second = obj.optInt("fst2", obj.optInt("second", -1))
            require(first > 0 && second > 0) { "BAD_FST_PAIR" }
            return listOf(first, second)
        }
        val text = jsonString(json, "fstPair")
        if (text != null) {
            val parts = text.split('/', ',')
            require(parts.size == 2) { "BAD_FST_PAIR=$text" }
            val first = parts[0].trim().toIntOrNull()
            val second = parts[1].trim().toIntOrNull()
            require(first != null && second != null && first > 0 && second > 0) { "BAD_FST_PAIR=$text" }
            return listOf(first, second)
        }
        return profile.defaultBuilderResources
    }

    private fun jsonString(obj: JSONObject, key: String): String? {
        val value = obj.opt(key) ?: return null
        return value.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
    }
}

internal object GenericV1ManifestAdapter {
    private val SAFE_ROLE = Regex("^[a-z][a-z0-9_-]{0,31}$")

    private fun normalizeRole(raw: String): String {
        val key = raw.trim().lowercase(Locale.US)
        return FormatIds.ROLE_ALIASES[key] ?: key.takeIf { SAFE_ROLE.matches(it) }
            ?: throw IllegalArgumentException("BAD_ROLE=$raw")
    }

    fun adapt(json: JSONObject, profile: KeyboardProfile): ImportManifest {
        val format = json.optString("format").trim()
        require(format == FormatIds.GENERIC) { "BAD_FORMAT=$format" }
        val schemaId = json.optString("schemaId").trim().ifEmpty { "format-${json.optString("name")}" }
        val tablesArray = json.optJSONArray("tables") ?: throw IllegalArgumentException("MISSING_TABLES")
        val tables = ArrayList<TableDecl>()
        for (i in 0 until tablesArray.length()) {
            val obj = tablesArray.getJSONObject(i)
            val rawRole = obj.optString("role").trim().lowercase(Locale.US)
            val role = normalizeRole(rawRole)
            val path = obj.optString("path").trim()
            require(path.startsWith("tables/") && path.count { it == '/' } == 1 && path.endsWith(".txt")) {
                "BAD_TABLE_PATH=$path"
            }
            require(tables.none { it.role == role }) { "DUPLICATE_ROLE=$role" }
            tables.add(
                TableDecl(
                    role = role,
                    path = path,
                    sourceFormat = obj.optString("sourceFormat", FormatIds.TEXT_CANONICAL).trim(),
                    encoding = obj.optString("encoding", "utf-8").trim(),
                    required = obj.optBoolean("required", true),
                    legacyKeys = setOf(rawRole),
                )
            )
        }
        require(tables.any { it.role == FormatIds.ROLE_PRIMARY }) { "MISSING_PRIMARY_TABLE" }
        val builderObj = json.optJSONObject("builder") ?: throw IllegalArgumentException("MISSING_BUILDER")
        val adapter = builderObj.optString("adapter").trim()
        require(adapter == profile.builderAdapter) { "BAD_BUILDER_ADAPTER=$adapter" }
        val inputs = builderObj.optJSONArray("inputs")?.let { array ->
            (0 until array.length()).map { normalizeRole(array.getString(it)) }
        } ?: profile.tableRoles
        val resources = builderObj.optJSONArray("resources")?.let { array ->
            (0 until array.length()).map { array.getInt(it) }
        } ?: profile.defaultBuilderResources
        val targetsArray = json.optJSONArray("targets") ?: json.optJSONObject("activation")?.optJSONArray("targets")
        val targets = ArrayList<TargetDecl>()
        if (targetsArray != null) {
            for (i in 0 until targetsArray.length()) {
                val item = targetsArray.get(i)
                val raw = if (item is JSONObject) item.optString("id") else item.toString()
                val id = FormatIds.TARGET_ALIASES[raw.trim()] ?: throw IllegalArgumentException("BAD_TARGET=$raw")
                targets.add(TargetDecl(id, backup = if (item is JSONObject) item.optBoolean("backup", true) else true))
            }
        } else {
            for (id in profile.targetIds) targets.add(TargetDecl(id))
        }
        val output = json.optJSONObject("output")?.let { out ->
            ArtifactDecl(
                path = out.optString("path", "prebuilt/${profile.stagingName}").trim(),
                sha256 = out.optString("sha256").trim().lowercase(Locale.US).takeIf { it.isNotEmpty() },
                crc32 = if (out.isNull("crc32")) null else out.optLong("crc32", -1L),
                size = if (out.isNull("size")) null else out.optLong("size", -1L).takeIf { it >= 0L },
            )
        }
        return ImportManifest(
            format = FormatIds.GENERIC,
            schemaId = schemaId,
            name = json.optString("name", schemaId),
            version = json.optString("version", "1"),
            targetPackage = json.optString("targetPackage"),
            mode = json.optString("mode", "build"),
            tables = tables,
            builder = BuilderDecl(
                adapter = adapter,
                inputs = inputs,
                inputMode = builderObj.optString("inputMode", "ordered"),
                padWithFirst = builderObj.optBoolean("padWithFirst", false),
                resources = resources,
            ),
            artifact = output,
            targets = targets,
            inputMode = builderObj.optString("inputMode", "ordered"),
        )
    }
}
