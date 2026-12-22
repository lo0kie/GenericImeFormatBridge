package com.lookie.genericime.format

import java.io.File

internal object FormatIds {
    const val GENERIC = "ime.schema/1"
    const val LEGACY = "ime.schema/0"

    /** Legacy slot-style layout; neutral *.schema/1 aliases are also accepted by the parser. */
    fun isLegacyFormat(format: String): Boolean =
        format == LEGACY || (format.endsWith(".schema/1") && format != GENERIC)

    const val TEXT_BAIDU = "baidu-txt"
    const val TEXT_CANONICAL = "canonical-tsv"
    const val BUILDER_OKIM_3 = "okim.res-wubi-builder/3-stream"
    const val VALIDATOR_OWBD = "owbd"
    const val ROLE_PRIMARY = "primary"
    const val ROLE_SECONDARY = "secondary"
    const val ROLE_AUX = "aux"
    const val TARGET_PRIMARY = "dictionary/primary"
    const val TARGET_SECONDARY = "dictionary/secondary"

    val ROLE_ALIASES: Map<String, String> = mapOf(
        "primary" to ROLE_PRIMARY,
        "wb86" to ROLE_PRIMARY,
        "86" to ROLE_PRIMARY,
        "secondary" to ROLE_SECONDARY,
        "wb98" to ROLE_SECONDARY,
        "98" to ROLE_SECONDARY,
        "aux" to ROLE_AUX,
        "wbnew" to ROLE_AUX,
        "new" to ROLE_AUX,
        "06" to ROLE_AUX,
    )

    val TARGET_ALIASES: Map<String, String> = mapOf(
        TARGET_PRIMARY to TARGET_PRIMARY,
        TARGET_SECONDARY to TARGET_SECONDARY,
        "wb.bin" to TARGET_PRIMARY,
        "wb_down.bin" to TARGET_SECONDARY,
        "dictionary/secondary" to TARGET_SECONDARY,
        "dictionary/wb.bin" to TARGET_PRIMARY,
        "dictionary/wb_down.bin" to TARGET_SECONDARY,
    )
}

internal data class TableDecl(
    val role: String,
    val path: String,
    val sourceFormat: String = FormatIds.TEXT_CANONICAL,
    val encoding: String = "utf-8",
    val required: Boolean = true,
    val legacyKeys: Set<String> = emptySet(),
)

internal data class BuilderDecl(
    val adapter: String,
    val inputs: List<String>,
    val inputMode: String = "ordered",
    val padWithFirst: Boolean = false,
    val resources: List<Int> = emptyList(),
    val output: String = "dictionary-binary",
)

internal data class TargetDecl(
    val id: String,
    val backup: Boolean = true,
    val required: Boolean = true,
)

internal data class ArtifactDecl(
    val path: String,
    val sha256: String? = null,
    val crc32: Long? = null,
    val size: Long? = null,
)

internal data class ImportManifest(
    val format: String,
    val schemaId: String,
    val name: String,
    val version: String,
    val targetPackage: String,
    val mode: String,
    val tables: List<TableDecl>,
    val builder: BuilderDecl?,
    val artifact: ArtifactDecl?,
    val targets: List<TargetDecl>,
    val inputMode: String = "ordered",
    val legacySlots: Map<String, String> = emptyMap(),
    val legacyTargets: List<String> = emptyList(),
    val legacyFstPair: Pair<Int, Int>? = null,
)

internal data class ResolvedTable(
    val role: String,
    val file: File,
)

internal data class ResolvedTarget(
    val id: String,
    val path: String,
    val backup: Boolean,
    val required: Boolean,
)

internal data class FormatBuildPlan(
    val format: String,
    val builderAdapter: String,
    val inputs: List<File>,
    val resources: List<Int>,
    val output: File,
    val targets: List<ResolvedTarget>,
    val tables: Map<String, String>,
    val legacyInputPaths: Map<String, String>,
    val targetIds: List<String>,
    val formatParams: Map<String, String>,
)

internal interface DictionaryFormatValidator {
    val id: String
    fun isValid(bytes: ByteArray): Boolean
    fun crc32(bytes: ByteArray): Long
}

internal interface TextTableParser {
    val id: String
    fun convert(text: String): String
}

internal interface BuilderAdapter {
    val id: String
    val inputCount: Int
    val resourceCount: Int
    fun resolveInputs(tables: Map<String, File>, spec: BuilderDecl): List<File>
    fun build(inputs: List<File>, output: File, resources: List<Int>): Int
}
