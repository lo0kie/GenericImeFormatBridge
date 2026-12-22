package com.lookie.genericime.schema

import com.lookie.genericime.format.FormatIds

data class SchemeEntry(
    val slot: Int,                 // 1..3
    val id: String,
    val name: String,
    val version: String,
    val sourceSha256: String,
    val mode: String,              // build/prebuilt
    val fstPair: Pair<Int, Int>,
    val inputPaths: Map<String, String>,
    val outputPath: String,
    val outputSha256: String,
    val outputSize: Long,
    val sourceSize: Long = 0L,
    val entryCount: Long = 0L,
    val createdAt: Long,
    val status: String,            // active/standby/failed
    val format: String = FormatIds.GENERIC,
    val builderAdapter: String = FormatIds.BUILDER_OKIM_3,
    val resources: List<Int> = emptyList(),
    val tables: Map<String, String> = emptyMap(),
    val targetIds: List<String> = emptyList(),
    val formatParams: Map<String, String> = emptyMap(),
)

data class SchemeRegistry(
    val activeSlot: Int,           // 0 表示默认/无
    val schemes: List<SchemeEntry>
)
