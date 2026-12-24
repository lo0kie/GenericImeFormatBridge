package com.lookie.genericime.core

import android.util.Log
import com.lookie.genericime.YukiHookBridge
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.format.FormatRegistry
import com.lookie.genericime.schema.SchemaImportCoordinator
import com.lookie.genericime.schema.SchemaState
import com.lookie.genericime.schema.SchemaStateStore
import com.lookie.genericime.util.DigestUtil
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

object GenericImeRuntime {
    private val profile get() = TargetRuntime.current
    val RES_FILES: String get() = profile.resourcesDir
    val GENERICIME_DIR: String get() = profile.genericimeDir
    val GENERICIME_IMPORTS: String get() = "$GENERICIME_DIR/imports/current"
    val STAGING: String get() = profile.stagingFile
    val TARGET: String get() = FormatRegistry.targets(profile.targetIds, profile).first().path
    val WUBI_TARGETS: List<String> get() = profile.dictionaryNames.map { "$RES_FILES/$it" }
    val SOURCE: String? get() = profile.sourceTableFile
    private val OEM_ASSET: String get() = profile.defaultOemAsset
    private const val LIB_ASSET = "assets/genericime_native.so"
    private val NATIVE_DIR: String get() = profile.nativeLibraryDir
    private val LOCAL_LIB: String get() = "$NATIVE_DIR/libgenericime_native.so"
    private val prepared = AtomicBoolean(false)
    private val runtimeLock = Any()

    // Every startUp hook currently asks for the same validation 3+ times and the
    // same target digest twice. A validation is a full-file SHA-256+CRC pass, so
    // memoize it on (path,size,lastModified) — a changed file always misses.
    private data class ValidationKey(val path: String, val size: Long, val modified: Long)
    private data class ValidationValue(val key: ValidationKey, val valid: Boolean, val sha: String)
    @Volatile private var lastValidation: ValidationValue? = null
    private val digestCache = HashMap<ValidationKey, String>()
    private val legacyMigrationMarker get() = File(GENERICIME_DIR, ".legacy_staging_migrated")

    private fun validateCached(file: File): Pair<Boolean, String> {
        if (file.absolutePath == STAGING) return FormatRegistry.validateAndSha256(profile.outputFormat, file)
        val key = ValidationKey(file.absolutePath, file.length(), file.lastModified())
        val hit = lastValidation
        if (hit != null && hit.key == key) return hit.valid to hit.sha
        val result = FormatRegistry.validateAndSha256(profile.outputFormat, file)
        lastValidation = ValidationValue(key, result.first, result.second)
        return result
    }

    private fun sha256Cached(file: File): String = synchronized(digestCache) {
        if (file.absolutePath == STAGING) return DigestUtil.sha256Hex(file)
        val key = ValidationKey(file.absolutePath, file.length(), file.lastModified())
        digestCache[key] ?: DigestUtil.sha256Hex(file).also {
            if (digestCache.size > 16) digestCache.clear()
            digestCache[key] = it
        }
    }

    fun prepare() {
        if (!prepared.compareAndSet(false, true)) return
        try {
            synchronized(runtimeLock) {
            val state = readState()
            val keepImported = keepsImportedTables(state)
            File(RES_FILES).mkdirs()
            File(GENERICIME_DIR).mkdirs()
            File(profile.stagingDir).mkdirs()
            migrateLegacyStaging()
            File(NATIVE_DIR).mkdirs()
            if (profile.defaultAsset == null) {
                val legacyDefaultTable = File(GENERICIME_DIR, "wb86.txt")
                if (legacyDefaultTable.isFile && legacyDefaultTable.delete()) {
                    Log.i(TAG, "removed legacy default table ${legacyDefaultTable.absolutePath}")
                }
            }
            val lib = File(LOCAL_LIB)
            val nativeUpdated = writeNativeAssetIfChanged(lib)
            lib.setExecutable(true)
            lib.setWritable(false)
            NativeBridge.ensureLoaded(lib.absolutePath)
            NativeBridge.verifyConfiguredAbi()
            val defaultSource = when {
                profile.defaultAsset != null -> "asset"
                OEM_ASSET.isNotBlank() -> "oem"
                else -> "none"
            }
            Log.i(
                TAG,
                "prepared source=${SOURCE?.let { File(it).length() } ?: 0L} " +
                    "stage=${File(STAGING).length()} defaultSource=$defaultSource " +
                    "defaultOemAsset=$OEM_ASSET nativeUpdated=$nativeUpdated " +
                    "keepImported=$keepImported status=${state?.status ?: "NONE"}"
            )
            }
        } catch (t: Throwable) {
            prepared.set(false)
            throw t
        }
    }

    /**
     * Old builds kept the staged custom dictionary in files/resources/wb_custom.bin.
     * Move it to the module-owned staging directory so files/resources contains only
     * host resources (and no longer receives writes from us).
     */
    private fun migrateLegacyStaging() {
        val doneMarker = legacyMigrationMarker
        if (doneMarker.isFile) return
        val legacy = File(profile.resourcesDir, profile.stagingName)
        if (!legacy.isFile) {
            runCatching { doneMarker.writeText("v1\n") }.let { }
            return
        }
        val (valid, sha) = FormatRegistry.validateAndSha256(profile.outputFormat, legacy)
        if (!valid || legacy.length() < 16) {
            Log.e(TAG, "legacy staging invalid size=${legacy.length()} sha256=$sha path=${legacy.absolutePath}")
            runCatching { doneMarker.writeText("v1\n") }.let { }
            return
        }
        val current = File(STAGING)
        if (current.isFile) {
            if (legacy.delete()) Log.i(TAG, "removed stale legacy staging ${legacy.absolutePath}")
            runCatching { doneMarker.writeText("v1\n") }.let { }
            return
        }
        current.parentFile?.mkdirs()
        val moved = runCatching {
            Files.move(legacy.toPath(), current.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.isSuccess
        if (moved) {
            Log.i(TAG, "migrated legacy staging -> ${current.absolutePath} size=${current.length()}")
        } else {
            val copied = runCatching { legacy.copyTo(current, overwrite = true) }.isSuccess
            if (copied) Log.i(TAG, "copied legacy staging -> ${current.absolutePath} size=${current.length()}")
            else Log.e(TAG, "legacy staging migration failed from ${legacy.absolutePath}")
        }
        if (current.isFile && legacy.delete()) {
            Log.i(TAG, "removed legacy staging after migration ${legacy.absolutePath}")
        }
        if (current.isFile) runCatching { doneMarker.writeText("v1\n") }.let { }
    }

    fun consumePending(): Boolean {
        synchronized(runtimeLock) {
            val consumed = runCatching { SchemaImportCoordinator.consumePendingImport() }
                .onFailure { Log.e(TAG, "consumePending failed", it) }
                .getOrDefault(false)
            val state = readState()
            if (consumed) {
                invalidateStaleStaging(state)
            }
            Log.i(TAG, "consumePending consumed=$consumed status=${state?.status ?: "NONE"}")
            return consumed
        }
    }

    fun stageIfPresent(precomputedSha: String? = null, prevalidated: Boolean = false): Boolean {
        synchronized(runtimeLock) {
            val staged = File(STAGING)
            if (!staged.isFile) {
                val state = readState()
                if (state == null || !state.status.equals(SchemaStateStore.STATUS_ACTIVE, ignoreCase = true)) {
                    RuntimeShadow.deactivate()
                }
                Log.i(TAG, "stage skipped size=0 sha256=none status=NO_STAGING")
                return false
            }
            val size = staged.length()
            val actualSha = sha256Cached(staged)
            val valid = (if (prevalidated) true else validateCached(staged).first) &&
                (precomputedSha.isNullOrBlank() || actualSha.equals(precomputedSha, ignoreCase = true))
            val sha = actualSha
            if (!valid || size < 16) {
                Log.e(TAG, "stage invalid size=$size sha256=$sha expected=$precomputedSha status=INVALID_OWBD")
                return false
            }
            val state = readState()
            if (state == null || state.status.equals(SchemaStateStore.STATUS_FAILED, ignoreCase = true)) {
                // No active custom scheme: never touch files/resources. Deactivating the
                // shadow makes the host read its own OEM dictionary directly.
                RuntimeShadow.deactivate()
                Log.i(TAG, "stage skipped reason=NO_ACTIVE_SCHEME status=${state?.status ?: "NONE"}")
                return true
            }
            val originalTargets = resolveTargets(state)
            val shadowDir = RuntimeShadow.prepare(staged, originalTargets)
            if (shadowDir == null) {
                Log.e(TAG, "runtime shadow unavailable; refusing legacy target writes")
                RuntimeShadow.deactivate()
                return false
            }
            val targets = originalTargets.map { File(shadowDir, it.name) }
            Log.i(TAG, "stage routing=shadow dir=${shadowDir.absolutePath}")
            var allOk = true
            for (target in targets) {
                val ok = if (target.isFile && target.length() == size &&
                    sha256Cached(target).equals(sha, ignoreCase = true)
                ) {
                    true
                } else {
                    runCatching {
                        DigestUtil.copyAtomic(staged, target, backup = true)
                        true
                    }.onFailure {
                        Log.e(TAG, "stage write failed target=${target.path}", it)
                    }.getOrDefault(false)
                }
                if (!ok) allOk = false
                Log.i(
                    TAG,
                    "stage size=$size sha256=$sha target=${target.path} " +
                    "status=${if (ok) "OK" else "FAIL"} state=${state.status}"
                )
            }
            if (allOk && !RuntimeShadow.activate(shadowDir)) {
                Log.e(TAG, "shadow activation failed; refusing ACTIVE state")
                allOk = false
            }
            if (!allOk) RuntimeShadow.deactivate()
            if (allOk && !state.status.equals(SchemaStateStore.STATUS_ACTIVE, ignoreCase = true)) {
                runCatching {
                    SchemaStateStore.write(
                        state.copy(
                            status = SchemaStateStore.STATUS_ACTIVE,
                            message = "staged to ${targets.joinToString { File(it.path).name }}",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }.onFailure { Log.w(TAG, "state active update failed", it) }
            }
            return allOk
        }
    }

    fun buildIfNeeded(): Boolean {
        synchronized(runtimeLock) {
            val state = readState()
            val status = state?.status ?: "NONE"
            val stage = File(STAGING)
            if (state == null) {
                if (!stage.isFile) {
                    Log.i(TAG, "build skipped reason=NO_STATE_NO_STAGING status=NONE")
                    return false
                }
                val (valid, sha) = validateCached(stage)
                if (stage.length() >= 16 && valid) {
                    Log.i(TAG, "reuse staged dictionary size=${stage.length()} sha256=$sha status=REUSE state=NONE")
                    return true
                }
                val oldSize = stage.length()
                if (stage.delete()) {
                    Log.i(TAG, "stale staging removed size=$oldSize sha256=$sha status=NONE")
                }
                return false
            }

            val isPrebuilt = state.mode.equals("prebuilt", ignoreCase = true)
            val stageSize = if (stage.isFile) stage.length() else 0L
            val (stageOwbdValid, stageSha) = if (stage.isFile && stageSize >= 16) {
                validateCached(stage)
            } else {
                false to ""
            }
            val stageValid = stageSize >= 16 && stageOwbdValid
            val expectedSha = state.outputSha256.takeIf { it.isNotBlank() }
            val expectedSize = state.outputSize
            val shaMatches = !isPrebuilt || expectedSha == null || stageSha.equals(expectedSha, ignoreCase = true)
            val sizeMatches = !isPrebuilt || expectedSize <= 0L || stageSize == expectedSize
            val inputsFresh = inputsNotNewerThanStage(state, stage)

            if (stageValid && shaMatches && sizeMatches && inputsFresh && isActiveOrStaged(state)) {
                Log.i(TAG, "reuse staged dictionary size=$stageSize sha256=$stageSha status=REUSE state=$status")
                return true
            }
            if (stage.exists()) stage.delete()

            return try {
                ensureNativeLoaded()
                val mode = state.mode.lowercase()
                when {
                    mode == "prebuilt" -> buildPrebuilt(state, status)
                    mode == "build" -> buildFromState(state, status)
                    else -> {
                        Log.i(TAG, "build skipped unsupported state mode=$mode status=$status")
                        false
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "build failed status=ERROR state=$status", t)
                if (stage.exists()) stage.delete()
                RuntimeShadow.deactivate()
                false
            }
        }
    }

    private fun buildPrebuilt(state: SchemaState, status: String): Boolean {
        val stage = File(STAGING)
        val declared = state.outputPath.takeIf { it.isNotBlank() }?.let { resolveTarget(it) }
        if (!stage.exists() && declared != null && declared.exists()) {
            if (declared.length() < 16 || !validateCached(declared).first) {
                Log.e(TAG, "prebuilt output invalid size=${declared.length()} target=${declared.path} status=PREBUILT_FAIL state=$status")
                return false
            }
            DigestUtil.copyAtomic(declared, stage, backup = false)
        }
        val size = if (stage.isFile) stage.length() else 0L
        val (stageValid, sha) = validateCached(stage)
        val expectedSha = state.outputSha256.takeIf { it.isNotBlank() }
        val shaMatches = expectedSha == null || sha.equals(expectedSha, ignoreCase = true)
        val sizeMatches = state.outputSize <= 0L || size == state.outputSize
        if (size < 16 || !stageValid || !shaMatches || !sizeMatches) {
            Log.e(
                TAG,
                "prebuilt validation failed size=$size sha256=$sha expectedSha=$expectedSha " +
                    "status=PREBUILT_FAIL state=$status"
            )
            if (stage.exists()) stage.delete()
            return false
        }
        Log.i(TAG, "prebuilt validated size=$size sha256=$sha status=PREBUILT_OK state=$status")
        return true
    }

    private fun buildFromState(state: SchemaState, status: String): Boolean {
        val plan = FormatRegistry.planFromState(state, profile, File(STAGING))
        return runBuildPlan(plan, status)
    }

    private fun runBuildPlan(plan: com.lookie.genericime.format.FormatBuildPlan, status: String): Boolean {
        val builder = FormatRegistry.builder(plan.builderAdapter)
        val rc = builder.build(plan.inputs, plan.output, plan.resources)
        val size = if (plan.output.isFile) plan.output.length() else 0L
        val (valid, sha) = validateCached(plan.output)
        val resources = plan.resources.joinToString("/")
        if (rc != 0 || size < 16 || !valid) {
            Log.e(
                TAG,
                "native build failed rc=$rc size=$size adapter=${plan.builderAdapter} " +
                    "resources=$resources status=BUILD_FAIL state=$status"
            )
            if (plan.output.exists()) plan.output.delete()
            return false
        }
        Log.i(
            TAG,
            "built size=$size sha256=$sha adapter=${plan.builderAdapter} " +
                "resources=$resources status=BUILD_OK state=$status"
        )
        return true
    }

    private fun invalidateStaleStaging(state: SchemaState?) {
        val stage = File(STAGING)
        if (!stage.exists()) return
        val isPrebuilt = state?.mode?.equals("prebuilt", ignoreCase = true) == true
        val expectedSha = state?.outputSha256?.takeIf { it.isNotBlank() }
        val (valid, actual) = validateCached(stage)
        if (isPrebuilt && expectedSha != null && actual.equals(expectedSha, ignoreCase = true) &&
            stage.length() >= 16 && valid
        ) {
            Log.i(TAG, "staging matches new import size=${stage.length()} sha256=$actual status=${state.status}")
            return
        }
        val oldSize = stage.length()
        if (stage.delete()) {
            Log.i(TAG, "staging invalidated after import size=$oldSize status=${state?.status ?: "NONE"}")
        }
    }

    private fun inputsNotNewerThanStage(state: SchemaState, stage: File): Boolean {
        val inputs = if (state.tables.isNotEmpty()) state.tables.values else state.inputPaths.values
        if (state.mode.equals("build", ignoreCase = true)) {
            // build 模式的 outputSha256 是 OWBD 产物摘要，不能与输入表摘要比较；
            // 仅在 formatParams 显式提供输入摘要时额外核对，否则按 mtime 判断。
            val inputSha = state.formatParams["inputSha256"]
                ?: state.formatParams["inputDigest"]
            if (!inputSha.isNullOrBlank()) {
                val primary = runCatching {
                    FormatRegistry.planFromState(state, profile, File(STAGING)).inputs.firstOrNull()
                }.getOrNull()
                if (primary != null && primary.isFile) {
                    val tableSha = sha256Cached(primary)
                    if (tableSha.isNotBlank() && !tableSha.equals(inputSha, ignoreCase = true)) return false
                }
            }
        }
        val stageTime = stage.lastModified()
        return inputs.none { path ->
            val input = File(path)
            input.isFile && input.lastModified() > stageTime
        }
    }

    private fun resolveTargets(state: SchemaState?): List<File> {
        val planned = runCatching {
            val plan = if (state != null) {
                FormatRegistry.planFromState(state, profile, File(STAGING))
            } else {
                FormatRegistry.defaultPlan(profile, SOURCE?.let(::File), File(STAGING))
            }
            plan.targets.filter { it.required }.map { File(it.path) }
        }.getOrNull()
        val allowed = profile.dictionaryNames
        return planned?.filter { it.parentFile?.path == RES_FILES && it.name in allowed }
            ?.distinctBy { it.path }
            ?.ifEmpty { WUBI_TARGETS.map(::File) }
            ?: WUBI_TARGETS.map(::File)
    }

    private fun resolveTarget(raw: String): File = when {
        raw.startsWith("/") -> File(raw)
        raw.startsWith("files/") -> File("${profile.filesDir}/${raw.removePrefix("files/")}")
        raw.startsWith("resources/") -> File("$RES_FILES/${raw.removePrefix("resources/")}")
        else -> File("$RES_FILES/$raw")
    }

    private fun moveReplace(tmp: File, target: File) {
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Throwable) {
            if (!tmp.renameTo(target)) {
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (t: Throwable) {
                    throw IllegalStateException("cannot move ${tmp.path} -> ${target.path}", t)
                }
            }
        }
    }

    fun ensureNativeLoaded(): Boolean {
        val lib = File(LOCAL_LIB)
        return if (lib.exists()) {
            NativeBridge.ensureLoaded(lib.absolutePath)
            true
        } else {
            runCatching { NativeBridge.ensureLoaded() }.isSuccess
        }
    }

    private fun readState(): SchemaState? {
        return runCatching { SchemaStateStore.read() }
            .onFailure { Log.e(TAG, "read schema state failed", it) }
            .getOrNull()
    }

    private fun keepsImportedTables(state: SchemaState?): Boolean {
        if (state == null) return false
        return state.inputPaths.values.any { it.startsWith(GENERICIME_IMPORTS) || it.contains("/imports/current") }
    }

    private fun isActiveOrStaged(state: SchemaState): Boolean {
        return state.status.equals(SchemaStateStore.STATUS_ACTIVE, ignoreCase = true) ||
            state.status.equals("APPLIED", ignoreCase = true) ||
            state.status.equals("CANDIDATE", ignoreCase = true) ||
            state.status.equals(SchemaStateStore.STATUS_STAGED, ignoreCase = true)
    }

    private fun writeNativeAssetIfChanged(out: File): Boolean {
        val apk = YukiHookBridge.moduleApkPath ?: error("module APK path unavailable")
        ZipFile(apk).use { zip ->
            val e = zip.getEntry(LIB_ASSET) ?: error("missing APK entry $LIB_ASSET")
            if (out.isFile && e.size > 0L && out.length() == e.size) return false
            val tmp = File(NATIVE_DIR, "${out.name}.new")
            if (tmp.exists() && !tmp.delete()) throw IOException("delete stale native tmp failed: ${tmp.path}")
            zip.getInputStream(e).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (out.exists()) out.setWritable(true)
            moveReplace(tmp, out)
        }
        return true
    }

    private const val TAG = "GenericIme"
}
