package com.lookie.genericime.schema

import android.content.ContentResolver
import android.content.Context
import androidx.core.net.toUri
import android.net.Uri
import android.util.Log
import com.lookie.genericime.ShortCodePriorityHook
import com.lookie.genericime.compat.KeyboardProfile
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.core.GenericImeRuntime
import com.lookie.genericime.core.RuntimeShadow
import com.lookie.genericime.format.BuilderDecl
import com.lookie.genericime.format.FormatBuildPlan
import com.lookie.genericime.format.FormatIds
import com.lookie.genericime.format.FormatRegistry
import com.lookie.genericime.format.ImportManifest
import com.lookie.genericime.format.TableDecl
import com.lookie.genericime.format.TargetDecl
import com.lookie.genericime.util.DigestUtil
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.ZipFile

object SchemaImportCoordinator {
    const val TAG = "GenericIme"

    // Logical paths required by the import contract. The remote-file API is flat,
    // so its readable names are the basenames exposed below.
    const val MODULE_FILES = "/data/user/0/io.github.lo0kie.genericime/files/format_import"
    const val PENDING_ZIP = "$MODULE_FILES/active.zip"
    const val PENDING_TXT = "$MODULE_FILES/active.txt"
    const val APPLIED = "$MODULE_FILES/applied.json"

    const val REMOTE_PENDING_ZIP = "active.zip"
    const val REMOTE_PENDING_TXT = "active.txt"
    const val REMOTE_APPLIED = "applied.json"

    // Shared handoff directory. The LSPosed remote-file API resolves to the
    // daemon module directory, which is unavailable on this device, so the
    // receiver also publishes pending imports here for the keyboard process.
    const val SHARED_DIR = "/data/local/tmp/genericime_format_import"
    const val SHARED_PENDING_ZIP = "$SHARED_DIR/active.zip"
    const val SHARED_PENDING_TXT = "$SHARED_DIR/active.txt"
    const val SHARED_APPLIED = "$SHARED_DIR/applied.json"
    const val PROVIDER_AUTHORITY = "io.github.lo0kie.genericime.format_import"
    const val PROVIDER_URI = "content://$PROVIDER_AUTHORITY/active"

    const val STATUS_APPLIED = "APPLIED"
    const val STATUS_CANDIDATE = "CANDIDATE"
    const val STATUS_REJECTED = "REJECTED"

    const val STATUS_ACTIVE = "active"
    const val STATUS_STANDBY = "standby"
    const val STATUS_FAILED = "failed"
    const val STATUS_SKIPPED = "skipped"
    const val STATUS_DEFAULT = "default"

    const val MODE_BUILD = "build"
    const val MODE_PREBUILT = "prebuilt"

    private val KEYBOARD_FILES: String get() = TargetRuntime.current.filesDir
    private val GENERICIME_DIR: String get() = TargetRuntime.current.genericimeDir
    val IMPORTS_DIR: String get() = "$GENERICIME_DIR/imports/current"
    private val LOCAL_APPLIED: String get() = "$IMPORTS_DIR/applied.json"
    private val TARGET_PACKAGE: String get() = TargetRuntime.current.targetPackage
    private val profile: KeyboardProfile get() = TargetRuntime.current
    // Explicit legacy mirror only; generic code never invents this name.
    private const val LEGACY_OUTPUT_NAME = "wb_custom.bin"
    private const val MAX_SCHEMES = 3

    private val DEFAULT_FST_PAIR: Pair<Int, Int> get() = TargetRuntime.current.defaultFstPair
    private val DEFAULT_TARGETS: List<String> get() =
        FormatRegistry.targets(profile.targetIds, profile).map { File(it.path).name }
    private val ALLOWED_TARGETS: Set<String> get() = DEFAULT_TARGETS.toSet()
    private val LOCK = Any()

    fun buildState(): SchemaState? = SchemaStateStore.read()

    fun consumePendingImport(): Boolean = synchronized(LOCK) {
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var sourceSize = 0L
        var mode = ""
        var fstPair = DEFAULT_FST_PAIR
        try {
            val providerPending = readProviderPending()
            val sharedZip = File(SHARED_PENDING_ZIP)
            val sharedTxt = File(SHARED_PENDING_TXT)
            val selected = when {
                providerPending != null -> {
                    Log.i(TAG, "pending source=provider uri=$PROVIDER_URI")
                    providerPending
                }
                sharedZip.isFile -> {
                    Log.i(TAG, "pending source=shared zip path=${sharedZip.absolutePath}")
                    REMOTE_PENDING_ZIP to sharedZip.readBytes()
                }
                sharedTxt.isFile -> {
                    Log.i(TAG, "pending source=shared txt path=${sharedTxt.absolutePath}")
                    REMOTE_PENDING_TXT to sharedTxt.readBytes()
                }
                else -> return@synchronized false
            }
            val pendingName = selected.first
            val bytes = selected.second
            sourceSha = sha256Hex(bytes)
            importBytesLocked(pendingName, bytes, 0, null, sourceShaHint = sourceSha)
        } catch (t: Throwable) {
            val error = describe(t)
            writeFailedState(0, schemaId, version, sourceSha, mode, fstPair, error = error)
            logEvent(0, schemaId, version, sourceSha, mode, STATUS_FAILED, error = error)
            false
        }
    }

    fun importFromPath(
        path: String,
        slot: Int = 0,
        name: String? = null,
        format: String? = null,
        formatVersion: String? = null,
    ): Boolean = synchronized(LOCK) {
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var sourceSize = 0L
        var mode = ""
        var fstPair = DEFAULT_FST_PAIR
        try {
            if (!isAllowedImportPath(path)) {
                throw SecurityException("import path outside allowed directories: $path")
            }
            val file = File(path)
            if (!file.isFile) throw FileNotFoundException("not a file: $path")
            val bytes = file.readBytes()
            val pendingName = detectPendingName(bytes, file.name)
            val displayName = name ?: file.nameWithoutExtension.ifBlank { pendingName.substringBefore('.') }
            sourceSha = sha256Hex(bytes)
            Log.i(TAG, "import from path=$path name=$pendingName slot=$slot size=${bytes.size}")
            importBytesLocked(pendingName, bytes, slot, displayName, format, formatVersion, sourceSha)
        } catch (t: Throwable) {
            val error = describe(t)
            writeFailedState(slot, schemaId, version, sourceSha, mode, fstPair, error = error)
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_FAILED, error = error)
            false
        }
    }

    fun importFromUri(
        uri: Uri,
        context: Context,
        slot: Int = 0,
        name: String? = null,
        format: String? = null,
        formatVersion: String? = null,
    ): Boolean = synchronized(LOCK) {
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var mode = ""
        var fstPair = DEFAULT_FST_PAIR
        try {
            val resolver: ContentResolver = context.contentResolver
            if (uri.scheme == "file" && !isAllowedImportPath(uri.path.orEmpty())) {
                throw SecurityException("import uri outside allowed directories: $uri")
            }
            val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw FileNotFoundException("cannot open uri: $uri")
            val leaf = uri.lastPathSegment?.substringAfterLast('/') ?: name ?: "import"
            val pendingName = detectPendingName(bytes, leaf)
            val displayName = name ?: leaf.substringBeforeLast('.', leaf)
            sourceSha = sha256Hex(bytes)
            Log.i(TAG, "import from uri=$uri name=$pendingName slot=$slot size=${bytes.size}")
            importBytesLocked(pendingName, bytes, slot, displayName, format, formatVersion, sourceSha)
        } catch (t: Throwable) {
            val error = describe(t)
            writeFailedState(slot, schemaId, version, sourceSha, mode, fstPair, error = error)
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_FAILED, error = error)
            false
        }
    }

    /** Only accept import sources from the module-owned handoff directories. */
    fun isAllowedImportPath(path: String): Boolean {
        val canonical = runCatching { File(path).canonicalPath }.getOrNull() ?: return false
        val roots = listOf(
            SHARED_DIR,
            "${TargetRuntime.current.filesDir}/format_import",
            "${GenericImeRuntime.GENERICIME_DIR}/imports",
        )
        return roots.any { root ->
            runCatching { canonical.startsWith(File(root).canonicalPath + File.separator) }
                .getOrDefault(false)
        }
    }

    private fun importBytesLocked(
        pendingName: String,
        bytes: ByteArray,
        requestedSlot: Int,
        requestedName: String?,
        format: String? = null,
        formatVersion: String? = null,
        sourceShaHint: String = "",
    ): Boolean {
        var slot = requestedSlot
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var sourceSize = 0L
        var mode = ""
        var fstPair = DEFAULT_FST_PAIR
        var previousRegistry: SchemeRegistry? = null
        var previousState: SchemaState? = null
        var previousStage: File? = null
        var stateWritten = false
        var committed = false
        var slotDir: File? = null
        var slotBackup: File? = null
        Log.i(TAG, "import format=${format ?: "-"} formatVersion=${formatVersion ?: "-"} pendingName=$pendingName")

        try {
            sourceSha = sourceShaHint.ifEmpty { sha256Hex(bytes) }
            if (sourceSha.isEmpty()) throw IllegalArgumentException("empty import payload")
            sourceSize = bytes.size.toLong()

            val registry = SchemeRegistryStore.read()
            val duplicate = registry.schemes.firstOrNull {
                it.sourceSha256.equals(sourceSha, ignoreCase = true)
            }
            if (duplicate != null) {
                logEvent(
                    duplicate.slot, duplicate.id, duplicate.version, sourceSha, duplicate.mode,
                    STATUS_SKIPPED, "duplicate slot=${duplicate.slot}"
                )
                return false
            }

            slot = if (requestedSlot == 0) {
                SchemeRegistryStore.nextFreeSlot() ?: throw IllegalStateException("MAX_3_SCHEMES")
            } else {
                require(requestedSlot in 1..MAX_SCHEMES) { "invalid slot=$requestedSlot" }
                requestedSlot
            }
            require(slot in 1..MAX_SCHEMES) { "invalid slot=$slot" }

            GenericImeRuntime.prepare()

            val tempDir = File(SchemeRegistryStore.slotDir(slot) + ".tmp")
            deleteRecursively(tempDir)
            slotDir = File(SchemeRegistryStore.slotDir(slot))
            slotBackup = File(slotDir.parentFile, "${slotDir.name}.prev")
            val dir = slotDir
            val backup = slotBackup
            deleteRecursively(backup)
            if (!tempDir.mkdirs()) throw IOException("mkdir failed: ${tempDir.absolutePath}")
            val tempTables = File(tempDir, "tables")
            if (!tempTables.mkdirs()) throw IOException("mkdir failed: ${tempTables.absolutePath}")
            val slotOutput = File(tempDir, LEGACY_OUTPUT_NAME)
            val tempInputs = LinkedHashMap<String, String>()
            var plan: FormatBuildPlan =
                FormatRegistry.defaultPlan(profile, GenericImeRuntime.SOURCE?.let(::File), slotOutput)
            var outputSha = ""
            var outputSize = 0L

            var targets: List<String> = DEFAULT_TARGETS
            if (isZipPayload(bytes, pendingName)) {
                val content = SchemaPackage.parseAndVerify(bytes)
                val manifest = (content.parsedManifest as? ImportManifest) ?: FormatRegistry.parseManifest(
                    JSONObject(content.manifestJson.ifBlank { legacyManifestJson(content.manifest).toString() }),
                    profile,
                )
                if (manifest.targetPackage.isNotBlank() && manifest.targetPackage != TARGET_PACKAGE) {
                    throw IllegalArgumentException("targetPackage mismatch: ${manifest.targetPackage}")
                }
                schemaId = manifest.schemaId.ifBlank { "schema-slot-$slot" }
                if (registry.schemes.any { it.id.equals(schemaId, ignoreCase = true) }) {
                    schemaId = "$schemaId-${sourceSha.take(8)}"
                }
                version = manifest.version.ifBlank { "1" }
                fstPair = manifest.legacyFstPair ?: DEFAULT_FST_PAIR
                mode = when {
                    manifest.mode.contains(MODE_PREBUILT, ignoreCase = true) || content.prebuilt != null -> MODE_PREBUILT
                    else -> MODE_BUILD
                }
                val tableFiles = LinkedHashMap<String, File>()
                manifest.tables.forEach { decl ->
                    val raw = resolveTableText(content.tables, decl)
                    val canonical = FormatRegistry.textParser(decl.sourceFormat).convert(raw)
                    tableFiles[decl.role] = writeTableTo(tempTables, decl.role, canonical)
                }
                plan = FormatRegistry.plan(manifest, tableFiles, slotOutput, profile)
                targets = plan.targets.map { File(it.path).name }
                tempInputs.putAll(plan.legacyInputPaths)
                if (mode == MODE_PREBUILT) {
                    val prebuilt = content.prebuilt ?: throw IllegalArgumentException("prebuilt payload missing")
                    writeOwbd(slotOutput, prebuilt).let { (sha, size) ->
                        outputSha = sha
                        outputSize = size
                    }
                } else {
                    buildOwbd(plan).let { (sha, size) ->
                        outputSha = sha
                        outputSize = size
                    }
                }
            } else {
                val text = CodeTableTextImporter.decode(bytes)
                val parser = if (format?.trim().equals(FormatIds.TEXT_CANONICAL, ignoreCase = true)) {
                    FormatRegistry.textParser(FormatIds.TEXT_CANONICAL)
                } else {
                    FormatRegistry.textParser(FormatIds.TEXT_BAIDU)
                }
                val table = parser.convert(text)
                schemaId = "baidu-txt-${sourceSha.take(8)}"
                version = "1"
                mode = MODE_BUILD
                fstPair = DEFAULT_FST_PAIR
                val role = profile.defaultTableRole
                val tableFiles = mapOf(role to writeTableTo(tempTables, role, table))
                val manifest = ImportManifest(
                    format = FormatIds.GENERIC,
                    schemaId = schemaId,
                    name = requestedName ?: schemaId,
                    version = version,
                    targetPackage = profile.targetPackage,
                    mode = MODE_BUILD,
                    tables = listOf(
                        TableDecl(role, "tables/$role.txt", sourceFormat = FormatIds.TEXT_CANONICAL)
                    ),
                    builder = BuilderDecl(
                        adapter = profile.builderAdapter,
                        inputs = profile.tableRoles,
                        inputMode = "mirror",
                        resources = profile.defaultBuilderResources,
                    ),
                    artifact = null,
                    targets = profile.targetIds.map(::TargetDecl),
                    inputMode = "mirror",
                )
                plan = FormatRegistry.plan(manifest, tableFiles, slotOutput, profile)
                targets = plan.targets.map { File(it.path).name }
                tempInputs.putAll(plan.legacyInputPaths)
                buildOwbd(plan).let { (sha, size) ->
                    outputSha = sha
                    outputSize = size
                }
            }

            // Publish STAGING and targets before replacing the slot directory so a
            // stage failure leaves any previously active scheme untouched.
            previousRegistry = SchemeRegistryStore.read()
            previousState = SchemaStateStore.read()
            val stage = File(GenericImeRuntime.STAGING)
            previousStage = backupStageForRollback(stage)

            val finalTables = finalTablePaths(plan, File(SchemeRegistryStore.slotDir(slot)))
            val entryCount = countTableEntries(finalTables)
            val pendingEntry = SchemeEntry(
                slot = slot,
                id = schemaId,
                name = requestedName?.takeIf { it.isNotBlank() } ?: schemaId,
                version = version,
                sourceSha256 = sourceSha,
                mode = mode,
                fstPair = fstPair,
                inputPaths = tempInputs,
                outputPath = File(SchemeRegistryStore.slotDir(slot), LEGACY_OUTPUT_NAME).absolutePath,
                outputSha256 = outputSha,
                outputSize = outputSize,
                sourceSize = sourceSize,
                entryCount = entryCount,
                createdAt = registry.schemes.firstOrNull { it.slot == slot }?.createdAt
                    ?: System.currentTimeMillis(),
                status = STATUS_ACTIVE,
                format = plan.format,
                builderAdapter = plan.builderAdapter,
                resources = plan.resources,
                tables = finalTables,
                targetIds = plan.targetIds,
                formatParams = plan.formatParams,
            )
            SchemaStateStore.write(
                stateFor(pendingEntry, SchemaStateStore.STATUS_ACTIVE, "imported $pendingName", targets)
            )
            stateWritten = true
            DigestUtil.copyAtomic(slotOutput, stage, backup = false)
            if (!GenericImeRuntime.stageIfPresent(outputSha, prevalidated = true) ||
                RuntimeShadow.activeDir() == null
            ) {
                throw IOException("stageIfPresent did not activate runtime shadow")
            }

            if (dir.exists() && !dir.renameTo(backup)) {
                throw IOException("cannot back up existing slot dir: ${dir.absolutePath}")
            }
            val swapped = runCatching {
                if (!dir.mkdirs()) throw IOException("mkdir failed: ${dir.absolutePath}")
                tempDir.listFiles()?.forEach { child ->
                    moveRecursively(child, File(dir, child.name))
                }
                deleteRecursively(tempDir)
            }.onFailure {
                deleteRecursively(dir)
                if (backup.exists() && !backup.renameTo(dir)) {
                    Log.e(TAG, "failed to restore slot dir backup ${backup.absolutePath}")
                }
            }.isSuccess
            if (!swapped) throw IOException("slot directory swap failed")

            val finalInputs = FormatRegistry.legacyInputPaths(finalTables.mapValues { File(it.value) }, profile)
            val entry = pendingEntry.copy(inputPaths = finalInputs)
            val latest = SchemeRegistryStore.read()
            val nextSchemes = latest.schemes
                .filter { it.slot != slot }
                .map { it.copy(status = STATUS_STANDBY) }
                .toMutableList()
            nextSchemes.add(entry)
            SchemeRegistryStore.write(
                latest.copy(activeSlot = slot, schemes = nextSchemes.sortedBy { it.slot })
            )
            SchemaStateStore.write(
                stateFor(entry, SchemaStateStore.STATUS_ACTIVE, "imported $pendingName", targets)
            )
            writeEntryJson(entry)
            stateWritten = false
            committed = true
            runCatching { if (backup.exists()) deleteRecursively(backup) }.let { }
            runCatching { previousStage?.delete() }.let { }

            runCatching { writeAppliedLedger(sourceSha, entry.id, entry.version, entry.mode) }
                .onFailure { Log.w(TAG, "write applied ledger failed error=${it.message}") }
            exportRegistry()
            runCatching { ShortCodePriorityHook.reload() }
                .onFailure { Log.w(TAG, "reload short code ranks after import failed error=${describe(it)}") }
            logEvent(
                slot, entry.id, entry.version, sourceSha, entry.mode, STATUS_ACTIVE,
                "outputSha256=$outputSha outputSize=$outputSize fstPair=${fstPair.first}/${fstPair.second}"
            )
            return true
        } catch (t: Throwable) {
            val error = describe(t)
            if (slotBackup != null && slotBackup.exists() && slotDir != null) {
                deleteRecursively(slotDir)
                if (!slotBackup.renameTo(slotDir)) {
                    Log.e(TAG, "rollback slot dir failed backup=${slotBackup.absolutePath}")
                }
            }
            if (stateWritten && !committed) {
                restorePreviousRuntime(previousRegistry, previousState, previousStage)
            }
            runCatching { deleteRecursively(File(SchemeRegistryStore.slotDir(slot) + ".tmp")) }.let { }
            if (previousState == null || previousStage == null) {
                writeFailedState(slot, schemaId, version, sourceSha, mode, fstPair, error = error)
            } else {
                logEvent(slot, schemaId, version, sourceSha, mode, STATUS_FAILED, "preserved previous active scheme", error)
            }
            return false
        }
    }

    fun listSchemes(): String = synchronized(LOCK) {
        try {
            exportRegistry()
            val registry = SchemeRegistryStore.read()
            val lines = ArrayList<String>(registry.schemes.size + 1)
            lines.add("SCHEMES activeSlot=${registry.activeSlot} count=${registry.schemes.size} max=$MAX_SCHEMES")
            if (registry.schemes.isEmpty()) {
                lines.add("SCHEME slot=0 id=none name=default version=asset status=$STATUS_DEFAULT")
            } else {
                registry.schemes.sortedBy { it.slot }.forEach { entry ->
                    val line = "SCHEME slot=${entry.slot} id=${entry.id} name=${entry.name} " +
                        "version=${entry.version} sourceSha256=${entry.sourceSha256} mode=${entry.mode} " +
                        "fstPair=${entry.fstPair.first}/${entry.fstPair.second} status=${entry.status} " +
                        "outputSha256=${entry.outputSha256} outputSize=${entry.outputSize}"
                    lines.add(line)
                    Log.i(TAG, line)
                }
            }
            Log.i(TAG, lines.first())
            lines.joinToString("\n")
        } catch (t: Throwable) {
            val error = describe(t)
            val line = "SCHEME slot=0 id=none name=none version=none status=$STATUS_FAILED error=$error"
            Log.e(TAG, line)
            line
        }
    }

    fun switchScheme(slot: Int): Boolean = synchronized(LOCK) {
        switchSchemeLocked(slot)
    }

    private fun switchSchemeLocked(slot: Int): Boolean {
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var mode = ""
        var fstPair = DEFAULT_FST_PAIR
        var previousRegistry: SchemeRegistry? = null
        var previousState: SchemaState? = null
        var previousStage: File? = null
        var stateWritten = false
        try {
            require(slot in 1..MAX_SCHEMES) { "invalid slot=$slot" }
            val entry = SchemeRegistryStore.find(slot)
                ?: throw FileNotFoundException("scheme not found: slot=$slot")
            schemaId = entry.id
            version = entry.version
            sourceSha = entry.sourceSha256
            mode = entry.mode
            fstPair = entry.fstPair
            val output = File(entry.outputPath)
            if (!output.isFile) throw FileNotFoundException("missing slot owbd: ${output.absolutePath}")
            val (valid, sha) = FormatRegistry.validateAndSha256(profile.outputFormat, output)
            if (!valid) throw IllegalArgumentException("invalid slot owbd")
            if (entry.outputSha256.isNotBlank() && !sha.equals(entry.outputSha256, ignoreCase = true)) {
                throw IllegalArgumentException("owbd sha256 mismatch: expected=${entry.outputSha256} actual=$sha")
            }

            GenericImeRuntime.prepare()
            val registry = SchemeRegistryStore.read()
            previousRegistry = registry
            previousState = SchemaStateStore.read()
            val stage = File(GenericImeRuntime.STAGING)
            previousStage = backupStageForRollback(stage)
            val activeEntry = entry.copy(outputSha256 = sha, outputSize = output.length(), status = STATUS_ACTIVE)
            stateWritten = true
            SchemeRegistryStore.write(
                registry.copy(
                    activeSlot = slot,
                    schemes = registry.schemes.map {
                        if (it.slot == slot) activeEntry else it.copy(status = STATUS_STANDBY)
                    }
                )
            )
            writeEntryJson(activeEntry)
            SchemaStateStore.write(
                stateFor(activeEntry, SchemaStateStore.STATUS_ACTIVE, "switched to slot=$slot")
            )
            DigestUtil.copyAtomic(output, stage, backup = false)
            if (!GenericImeRuntime.stageIfPresent(sha, prevalidated = true) ||
                RuntimeShadow.activeDir() == null
            ) throw IOException("stageIfPresent did not activate runtime shadow")
            stateWritten = false
            runCatching { previousStage?.delete() }.let { }
            runCatching { writeAppliedLedger(activeEntry.sourceSha256, activeEntry.id, activeEntry.version, activeEntry.mode) }
                .onFailure { Log.w(TAG, "write applied ledger failed error=${it.message}") }
            exportRegistry()
            runCatching { ShortCodePriorityHook.reload() }
                .onFailure { Log.w(TAG, "reload short code ranks after switch failed error=${describe(it)}") }
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_ACTIVE, "switched outputSha256=$sha")
            return true
        } catch (t: Throwable) {
            val error = describe(t)
            if (stateWritten) {
                restorePreviousRuntime(previousRegistry, previousState, previousStage)
            }
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_FAILED, "switch failed", error)
            return false
        }
    }

    fun deleteScheme(slot: Int): Boolean = synchronized(LOCK) {
        var schemaId = ""
        var version = ""
        var sourceSha = ""
        var mode = ""
        try {
            require(slot in 1..MAX_SCHEMES) { "invalid slot=$slot" }
            val entry = SchemeRegistryStore.find(slot)
                ?: throw FileNotFoundException("scheme not found: slot=$slot")
            schemaId = entry.id
            version = entry.version
            sourceSha = entry.sourceSha256
            mode = entry.mode
            val wasActive = SchemeRegistryStore.read().activeSlot == slot

            SchemeRegistryStore.remove(slot)
            val registry = SchemeRegistryStore.read()
            if (registry.activeSlot == slot) {
                SchemeRegistryStore.write(registry.copy(activeSlot = 0))
            }
            deleteRecursively(File(SchemeRegistryStore.slotDir(slot)))
            exportRegistry()
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_SKIPPED, "deleted")

            if (!wasActive) return@synchronized true
            // Deleting the active scheme always falls back to the built-in dictionary,
            // matching the delete confirmation dialog; other imported slots stay saved.
            SchemaStateStore.clear()
            return@synchronized restoreDefaultLocked(clearCustom = false)
        } catch (t: Throwable) {
            val error = describe(t)
            logEvent(slot, schemaId, version, sourceSha, mode, STATUS_FAILED, "delete failed", error)
            false
        }
    }

    fun restoreDefault(): Boolean = synchronized(LOCK) {
        restoreDefaultLocked()
    }

    /** Deactivate a custom scheme when a built-in Wubi scheme is selected, keeping saved slots. */
    fun activateBuiltIn(): Boolean = synchronized(LOCK) {
        val registry = SchemeRegistryStore.read()
        if (registry.activeSlot == 0) return@synchronized true
        SchemeRegistryStore.write(registry.copy(activeSlot = 0))
        SchemaStateStore.clear()
        restoreDefaultLocked(clearCustom = false)
    }

    private fun restoreDefaultLocked(clearCustom: Boolean = true): Boolean {
        var cleared = false
        if (clearCustom) {
            try {
                clearCustomStateLocked()
                cleared = true
            } catch (t: Throwable) {
                Log.e(TAG, "restoreDefault clear custom state failed error=${describe(t)}")
                return false
            }
        }
        try {
            SchemaStateStore.clear()
        } catch (t: Throwable) {
            Log.e(TAG, "restoreDefault clear state failed error=${describe(t)}")
            return false
        }
        val stage = File(GenericImeRuntime.STAGING)
        runCatching {
            if (stage.exists() && !stage.delete()) {
                Log.w(TAG, "delete staging failed: ${stage.absolutePath}")
            }
        }.let { }

        // Host files/resources/wb*.bin are OEM-owned: RuntimeShadow.prepare() restored
        // them once before the shadow was first activated. Deactivating the shadow is
        // enough to return the engine to the OEM dictionary; never write staging/OEM here.
        if (!RuntimeShadow.deactivate()) {
            Log.e(TAG, "restoreDefault failed to deactivate runtime shadow")
            return false
        }
        runCatching { GenericImeRuntime.prepare() }
            .onFailure { Log.w(TAG, "prepare during restoreDefault failed error=${describe(it)}") }
        exportRegistry()
        runCatching { ShortCodePriorityHook.reload() }
            .onFailure { Log.w(TAG, "reload short code ranks after restoreDefault failed error=${describe(it)}") }
        logEvent(
            0, "default", "oem", "", MODE_PREBUILT, STATUS_DEFAULT,
            "cleared=$cleared oemAsset=${profile.defaultOemAsset} shadow=deactivated"
        )
        return true
    }

    /**
     * Extract the installed host APK's OEM dictionary asset into [tmp], validate it
     * as OWBD and return its SHA-256. Shared by OEM restore and the runtime-shadow
     * baseline migration.
     */
    internal fun extractOemAssetTo(tmp: File): String {
        val profile = TargetRuntime.current
        val oemAsset = profile.defaultOemAsset
        val apk = targetApkSourceDir()
            ?: throw IOException("target APK sourceDir unavailable")
        tmp.parentFile?.mkdirs()
        if (tmp.exists() && !tmp.delete()) throw IOException("delete stale OEM tmp failed: ${tmp.absolutePath}")
        try {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry(oemAsset)
                    ?: throw IOException("missing OEM asset $oemAsset in $apk")
                if (entry.size <= 0L) throw IOException("empty OEM asset $oemAsset")
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
                }
            }
            val (valid, sha) = FormatRegistry.validateAndSha256(profile.outputFormat, tmp)
            if (!valid) {
                throw IOException("invalid OEM asset $oemAsset size=${tmp.length()} sha256=$sha")
            }
            return sha
        } catch (t: Throwable) {
            runCatching { tmp.delete() }.let { }
            throw t
        }
    }

    private fun countTableEntries(tables: Map<String, String>): Long {
        val seen = HashSet<String>()
        var total = 0L
        for (path in tables.values) {
            if (!seen.add(path)) continue
            val file = File(path)
            if (!file.isFile) continue
            total += runCatching {
                file.useLines { lines -> lines.count { it.isNotBlank() }.toLong() }
            }.getOrDefault(0L)
        }
        return total
    }

    private fun clearCustomStateLocked() {
        SchemeRegistryStore.clear()
        for (slot in 1..MAX_SCHEMES) {
            deleteRecursively(File(SchemeRegistryStore.slotDir(slot)))
        }
        SchemaStateStore.clear()
        clearAppliedLedger()
        clearDirContents(File(IMPORTS_DIR))
    }

    private fun targetApkSourceDir(): String? {
        val context = currentContext()
        val direct = context?.takeIf { it.packageName == profile.targetPackage }
            ?.applicationInfo?.sourceDir
        if (!direct.isNullOrBlank()) return direct
        val pm = context?.packageManager ?: return null
        return runCatching { pm.getApplicationInfo(profile.targetPackage, 0).sourceDir }
            .onFailure { Log.w(TAG, "getApplicationInfo failed error=${describe(it)}") }
            .getOrNull()
    }


    private val currentApplicationMethod: Method? by lazy {
        runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication")
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun currentContext(): Context? = try {
        currentApplicationMethod?.invoke(null) as? Context
    } catch (t: Throwable) {
        Log.w(TAG, "currentContext failed error=${t.message}")
        null
    }

    private fun readProviderPending(): Pair<String, ByteArray>? {
        val context = currentContext() ?: return null
        val uri = PROVIDER_URI.toUri()
        val bytes = try {
            val resolver: ContentResolver = context.contentResolver
            resolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (t: Throwable) {
            Log.w(TAG, "provider pending unavailable error=${t.message}")
            null
        } ?: return null
        return detectPendingName(bytes, uri.lastPathSegment) to bytes
    }

    private fun detectPendingName(bytes: ByteArray, hint: String?): String {
        if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
            return REMOTE_PENDING_ZIP
        }
        val extension = hint?.substringAfterLast('.', "")?.lowercase(Locale.ROOT)
        return if (extension == "zip") REMOTE_PENDING_ZIP else REMOTE_PENDING_TXT
    }

    private fun isZipPayload(bytes: ByteArray, pendingName: String): Boolean {
        return pendingName == REMOTE_PENDING_ZIP ||
            (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte())
    }

    private fun writeTableTo(dir: File, role: String, text: String): File {
        val target = File(dir, "$role.txt")
        writeBytesAtomic(target, text.toByteArray(StandardCharsets.UTF_8))
        return target
    }

    private fun isValidArtifact(bytes: ByteArray): Boolean =
        FormatRegistry.validator(profile.outputFormat).isValid(bytes)

    private fun legacyManifestJson(manifest: SchemeManifest): JSONObject {
        val json = JSONObject()
            .put("format", FormatIds.LEGACY)
            .put("schemaId", manifest.schemaId)
            .put("version", manifest.version)
            .put("targetPackage", manifest.targetPackage)
            .put("mode", manifest.mode)
            .put("mirrorSingle", manifest.mirrorSingle)
            .put("fstPair", JSONArray().put(manifest.fstPair.first).put(manifest.fstPair.second))
        val slots = JSONObject()
        manifest.slots.forEach { (key, path) -> slots.put(key, path) }
        json.put("slots", slots)
        val targetArray = JSONArray()
        manifest.activation?.targets?.forEach { targetArray.put(it) }
        json.put(
            "activation",
            JSONObject()
                .put("backup", manifest.activation?.backup ?: true)
                .put("targets", targetArray)
        )
        val output = manifest.output
        if (output != null) {
            json.put(
                "output",
                JSONObject()
                    .put("path", output.path)
                    .put("sha256", output.sha256 ?: JSONObject.NULL)
                    .put("crc32", output.crc32 ?: JSONObject.NULL)
                    .put("size", output.size ?: JSONObject.NULL)
            )
        }
        return json
    }

    private fun resolveTableText(tables: Map<String, String>, decl: TableDecl): String {
        val base = decl.path.substringAfterLast('/')
        val candidates = LinkedHashSet<String>()
        candidates.add(base)
        candidates.add(base.removeSuffix(".txt"))
        candidates.add(decl.role)
        profile.legacyTableKeys[decl.role]?.let { candidates.add(it) }
        candidates.addAll(decl.legacyKeys)
        candidates.forEach { key ->
            val value = tables[key]?.takeIf { it.isNotBlank() }
            if (value != null) return value
        }
        throw IllegalArgumentException("missing table role=${decl.role}")
    }

    private fun finalTablePaths(plan: FormatBuildPlan, slotDir: File): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        plan.tables.forEach { (role, path) ->
            result[role] = File(slotDir, "tables/${File(path).name}").absolutePath
        }
        return result
    }

    private fun buildOwbd(
        plan: FormatBuildPlan,
    ): Pair<String, Long> {
        GenericImeRuntime.prepare()
        plan.output.parentFile?.mkdirs()
        if (plan.output.exists() && !plan.output.delete()) {
            throw IOException("delete old owbd failed: ${plan.output.absolutePath}")
        }
        val rc = FormatRegistry.builder(plan.builderAdapter)
            .build(plan.inputs, plan.output, plan.resources)
        if (rc != 0) throw IllegalStateException("native build rc=$rc")
        val (valid, sha) = FormatRegistry.validateAndSha256(profile.outputFormat, plan.output)
        if (!valid) {
            throw IllegalArgumentException("invalid built owbd size=${plan.output.length()}")
        }
        return sha to plan.output.length()
    }

    private fun writeOwbd(output: File, bytes: ByteArray): Pair<String, Long> {
        if (!isValidArtifact(bytes)) throw IllegalArgumentException("invalid prebuilt owbd")
        writeBytesAtomic(output, bytes)
        val (valid, writtenSha) = FormatRegistry.validateAndSha256(profile.outputFormat, output)
        if (!valid || !writtenSha.equals(sha256Hex(bytes), ignoreCase = true)) {
            throw IOException("prebuilt owbd sha256 verification failed: ${output.absolutePath}")
        }
        return writtenSha to output.length()
    }

    private fun stateFor(
        entry: SchemeEntry,
        status: String,
        message: String,
        targets: List<String> = DEFAULT_TARGETS,
    ): SchemaState = SchemaState(
        schemaId = entry.id,
        version = entry.version,
        sourceSha256 = entry.sourceSha256,
        mode = entry.mode,
        fstPair = entry.fstPair,
        inputPaths = entry.inputPaths,
        outputPath = entry.outputPath,
        outputSha256 = entry.outputSha256,
        outputSize = entry.outputSize,
        targets = targets,
        status = status,
        message = message,
        updatedAt = System.currentTimeMillis(),
        format = entry.format,
        builderAdapter = entry.builderAdapter,
        resources = entry.resources,
        tables = entry.tables,
        targetIds = entry.targetIds.ifEmpty { targets },
        formatParams = entry.formatParams,
    )

    private fun writeEntryJson(entry: SchemeEntry) {
        val inputs = JSONObject()
        entry.inputPaths.forEach { (key, value) -> inputs.put(key, value) }
        val tables = JSONObject()
        entry.tables.forEach { (key, value) -> tables.put(key, value) }
        val targets = JSONArray()
        entry.targetIds.forEach { targets.put(it) }
        val resources = JSONArray()
        entry.resources.forEach { resources.put(it) }
        val formatParams = JSONObject()
        entry.formatParams.forEach { (key, value) -> formatParams.put(key, value) }
        val json = JSONObject()
            .put("slot", entry.slot)
            .put("id", entry.id)
            .put("name", entry.name)
            .put("version", entry.version)
            .put("sourceSha256", entry.sourceSha256)
            .put("mode", entry.mode)
            .put("fst1", entry.fstPair.first)
            .put("fst2", entry.fstPair.second)
            .put("inputPaths", inputs)
            .put("outputPath", entry.outputPath)
            .put("outputSha256", entry.outputSha256)
            .put("outputSize", entry.outputSize)
            .put("createdAt", entry.createdAt)
            .put("status", entry.status)
            .put("format", entry.format)
            .put("builderAdapter", entry.builderAdapter)
            .put("resources", resources)
            .put("tables", tables)
            .put("targetIds", targets)
            .put("formatParams", formatParams)
        writeJsonAtomic(File(SchemeRegistryStore.slotDir(entry.slot), "entry.json"), json)
    }

    private fun writeAppliedLedger(sourceSha: String, schemaId: String, version: String, mode: String) {
        val json = JSONObject()
            .put("sourceSha256", sourceSha)
            .put("status", STATUS_APPLIED)
            .put("schemaId", schemaId)
            .put("version", version)
            .put("mode", mode)
            .put("time", System.currentTimeMillis())
        writeJsonAtomic(File(LOCAL_APPLIED), json)
        runCatching { writeJsonTruncating(File(SHARED_APPLIED), json) }
            .onFailure { Log.w(TAG, "write shared applied failed error=${it.message}") }
    }

    private fun clearAppliedLedger() {
        val cleared = JSONObject()
            .put("status", "CLEARED")
            .put("time", System.currentTimeMillis())
        runCatching { writeJsonAtomic(File(LOCAL_APPLIED), cleared) }.let { }
        runCatching { writeJsonTruncating(File(SHARED_APPLIED), cleared) }.let { }
    }

    private fun exportRegistry() {
        runCatching { SchemeRegistryStore.exportForAdb() }
            .onFailure { Log.w(TAG, "exportForAdb failed error=${it.message}") }
    }

    private fun restorePreviousRuntime(
        registry: SchemeRegistry?,
        state: SchemaState?,
        stageBackup: File?,
    ) {
        runCatching {
            if (registry != null) SchemeRegistryStore.write(registry) else SchemeRegistryStore.clear()
        }.onFailure { Log.w(TAG, "restore previous registry failed error=${it.message}") }
        runCatching {
            if (state != null) SchemaStateStore.write(state) else SchemaStateStore.clear()
        }.onFailure { Log.w(TAG, "restore previous state failed error=${it.message}") }
        if (state == null) RuntimeShadow.deactivate()
        runCatching {
            val stage = File(GenericImeRuntime.STAGING)
            if (stageBackup != null && stageBackup.isFile) {
                DigestUtil.copyAtomic(stageBackup, stage, backup = false)
                stageBackup.delete()
                GenericImeRuntime.stageIfPresent()
            } else if (stage.exists() && !stage.delete()) {
                Log.w(TAG, "delete staging failed during rollback: ${stage.absolutePath}")
            }
        }.onFailure { Log.w(TAG, "restore previous staging failed error=${it.message}") }
    }

    private fun backupStageForRollback(stage: File): File? {
        if (!stage.isFile) return null
        val backup = File(stage.parentFile, "${stage.name}.rollback")
        DigestUtil.copyAtomic(stage, backup, backup = false)
        return backup
    }

    private fun normalizeTargets(raw: List<String>?): List<String> {
        val result = LinkedHashSet<String>()
        raw?.forEach { item ->
            val normalized = item.trim().replace('\\', '/').substringAfterLast('/')
            if (normalized in ALLOWED_TARGETS) {
                result.add(normalized)
            }
        }
        return result.toList().ifEmpty { DEFAULT_TARGETS }
    }

    private fun writeFailedState(
        slot: Int,
        schemaId: String,
        version: String,
        sourceSha: String,
        mode: String,
        fstPair: Pair<Int, Int>,
        inputPaths: Map<String, String> = emptyMap(),
        outputPath: String = "",
        outputSha256: String = "",
        outputSize: Long = 0L,
        error: String? = null,
    ) {
        val state = SchemaState(
            schemaId = schemaId,
            version = version,
            sourceSha256 = sourceSha,
            mode = mode,
            fstPair = fstPair,
            inputPaths = inputPaths,
            outputPath = outputPath,
            outputSha256 = outputSha256,
            outputSize = outputSize,
            targets = DEFAULT_TARGETS,
            status = SchemaStateStore.STATUS_FAILED,
            message = "failed: ${error ?: "unknown error"}",
            updatedAt = System.currentTimeMillis(),
            format = profile.formatId,
            builderAdapter = profile.builderAdapter,
            resources = profile.defaultBuilderResources,
            tables = emptyMap(),
            targetIds = profile.targetIds,
            formatParams = profile.formatParams,
        )
        runCatching { SchemaStateStore.write(state) }
            .onFailure { Log.e(TAG, "write failed state failed", it) }
    }

    private fun logEvent(
        slot: Int,
        schemaId: String,
        version: String,
        sourceSha: String,
        mode: String,
        status: String,
        detail: String? = null,
        error: String? = null,
    ) {
        val line = "SCHEME slot=$slot id=$schemaId schemaId=$schemaId version=$version " +
            "sourceSha256=$sourceSha mode=$mode status=$status error=${error ?: "none"}" +
            (if (detail.isNullOrBlank()) "" else " $detail")
        if (status == STATUS_FAILED || status == STATUS_REJECTED) Log.e(TAG, line) else Log.i(TAG, line)
    }

    private fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private fun deleteRecursively(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach(::deleteRecursively)
        }
        if (!file.delete()) throw IOException("delete failed: ${file.absolutePath}")
    }

    private fun clearDirContents(dir: File) {
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach(::deleteRecursively)
    }

    private fun moveRecursively(from: File, to: File) {
        if (from.isDirectory) {
            if (!to.isDirectory && !to.mkdirs()) throw IOException("mkdir failed: ${to.absolutePath}")
            from.listFiles()?.forEach { child -> moveRecursively(child, File(to, child.name)) }
            if (!from.delete()) throw IOException("delete source dir failed: ${from.absolutePath}")
            return
        }
        if (to.exists() && !to.delete()) throw IOException("delete target failed: ${to.absolutePath}")
        if (!from.renameTo(to)) throw IOException("rename failed: ${from.absolutePath} -> ${to.absolutePath}")
    }
}

internal fun sha256Hex(bytes: ByteArray): String {
    return DigestUtil.sha256Hex(bytes)
}

internal fun readFileOrNull(file: File): ByteArray? {
    return if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null
}

internal fun readJsonObject(bytes: ByteArray?): JSONObject? {
    if (bytes == null) return null
    return try {
        JSONObject(String(bytes, StandardCharsets.UTF_8))
    } catch (_: Exception) {
        null
    }
}

private fun ensureParentDir(file: File) {
    val dir = file.parentFile
    if (dir != null && !dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
        throw IOException("mkdir failed: ${dir.absolutePath}")
    }
}

/** Atomic write for module-private files: unique temp file, fsync, rename. */
internal fun writeBytesAtomic(file: File, bytes: ByteArray) {
    val dir = file.parentFile
    ensureParentDir(file)
    val tmp = File(dir, "${file.name}.tmp.${System.nanoTime()}")
    try {
        FileOutputStream(tmp, false).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        val renamed = runCatching { tmp.renameTo(file) }.getOrDefault(false) ||
            runCatching {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.isSuccess
        if (!renamed) throw IOException("atomic rename failed: ${file.absolutePath}")
        applySharedPermissions(file, dir)
    } finally {
        if (tmp.exists()) runCatching { tmp.delete() }.let { }
    }
}

/** In-place truncate for shared /data/local/tmp handoff files under a sticky-bit dir. */
internal fun writeTextTruncating(file: File, bytes: ByteArray) {
    val dir = file.parentFile
    ensureParentDir(file)
    // Shared /data/local/tmp handoff files may be owned by shell from adb push.
    // In-place truncate avoids delete/rename failures under the sticky-bit dir.
    FileOutputStream(file).use {
        it.write(bytes)
        it.flush()
        it.fd.sync()
    }
    applySharedPermissions(file, dir)
}

private fun applySharedPermissions(file: File, dir: File?) {
    runCatching {
        file.setReadable(true, false)
        file.setWritable(true, false)
        dir?.setExecutable(true, false)
        dir?.setReadable(true, false)
    }.let { }
}

internal fun writeJsonAtomic(file: File, json: JSONObject) {
    writeBytesAtomic(file, json.toString().toByteArray(StandardCharsets.UTF_8))
}

internal fun writeJsonTruncating(file: File, json: JSONObject) {
    writeTextTruncating(file, json.toString().toByteArray(StandardCharsets.UTF_8))
}
