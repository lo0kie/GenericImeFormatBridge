package com.lookie.genericime.core

import android.system.Os
import android.util.Log
import com.lookie.genericime.compat.TargetRuntime
import com.lookie.genericime.schema.SchemaImportCoordinator
import com.lookie.genericime.util.DigestUtil
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime dictionary overlay.
 *
 * The host engine reads wb.bin/wb_down.bin from Kernel.getEngineDataDir(). Instead of
 * overwriting those files under files/resources (which stays custom even after the
 * module is disabled), keep them untouched and let Kernel.getEngineDataDir() resolve
 * to this shadow directory while a custom scheme is active. Non-dictionary resources
 * are symlinked back to the host directory; only wb.bin/wb_down.bin are real files
 * inside the shadow.
 */
internal object RuntimeShadow {
    private const val TAG = "GenericIme"
    private const val FIELD = "runtimeShadow"
    private const val MARKER = ".active"
    private const val MIGRATION_MARKER = ".oem_baseline_migrated"
    private val profile get() = TargetRuntime.current
    val root: File get() = File(profile.genericimeDir, "runtime")
    private val marker get() = File(root, MARKER)
    private val migrationMarker get() = File(profile.genericimeDir, MIGRATION_MARKER)
    private val sourceDir get() = File(profile.resourcesDir)
    private val dictNames get() = profile.dictionaryNames
    private val lock = Any()
    private val hookInstalled = AtomicBoolean(false)

    fun markHookInstalled() {
        hookInstalled.set(true)
    }

    fun isHookInstalled(): Boolean = hookInstalled.get()

    /** Returns the shadow directory only while a valid activated custom scheme is present. */
    fun activeDir(): File? = synchronized(lock) {
        val dir = root
        if (!marker.isFile || !dir.isDirectory || !hasValidDictionaries(dir)) {
            if (marker.isFile) deactivateLocked()
            return@synchronized null
        }
        dir
    }

    private fun hasValidDictionaries(dir: File): Boolean = dictNames.all { name ->
        val file = File(dir, name)
        file.isFile && file.length() >= 16
    }

    fun redirect(original: File): File = activeDir() ?: original

    fun activate(dir: File): Boolean = synchronized(lock) {
        if (!hookInstalled.get()) {
            Log.e(TAG, "$FIELD: cannot activate, Kernel#getEngineDataDir hook not installed")
            return@synchronized false
        }
        if (!hasValidDictionaries(dir)) {
            Log.e(TAG, "$FIELD: cannot activate, shadow dictionaries missing dir=${dir.absolutePath}")
            return@synchronized false
        }
        val tmp = File(dir, "$MARKER.tmp")
        val ok = runCatching {
            tmp.writeText("v1\n")
            Files.move(tmp.toPath(), marker.toPath(), StandardCopyOption.REPLACE_EXISTING)
            true
        }.onFailure {
            Log.e(TAG, "$FIELD: activate failed", it)
            runCatching { tmp.delete() }.let { }
        }.getOrDefault(false)
        if (ok) Log.i(TAG, "$FIELD: activated dir=${dir.absolutePath}")
        ok
    }

    fun deactivate(): Boolean = synchronized(lock) {
        deactivateLocked()
    }

    private fun deactivateLocked(): Boolean {
        val m = marker
        if (!m.exists()) return true
        val ok = runCatching { m.delete() }
            .onFailure { Log.e(TAG, "$FIELD: deactivate failed", it) }
            .getOrDefault(false)
        Log.i(TAG, "$FIELD: deactivated removed=$ok")
        return ok
    }

    /**
     * Prepare the shadow before stageIfPresent copies the new dictionary.
     * On first use after the old in-place implementation, restore the original OEM
     * dictionary files from the installed host APK once, guarded by a migration marker
     * in the module-private directory.
     */
    fun prepare(staged: File, originalTargets: List<File>): File? = synchronized(lock) {
        if (!hookInstalled.get()) {
            Log.e(TAG, "$FIELD: prepare refused, Kernel#getEngineDataDir hook not installed")
            return@synchronized null
        }
        val dir = root
        if (!dir.isDirectory && !dir.mkdirs()) {
            Log.e(TAG, "$FIELD: cannot create ${dir.absolutePath}")
            return null
        }
        if (!migrationMarker.isFile) {
            if (!restoreOemBaseline(originalTargets)) {
                Log.e(TAG, "$FIELD: OEM baseline migration failed; refusing shadow activation")
                return null
            }
            runCatching { migrationMarker.writeText("v1\n") }
                .onFailure { Log.e(TAG, "$FIELD: cannot persist migration marker", it) }
        }
        if (!syncLinks(dir)) {
            Log.e(TAG, "$FIELD: mirror non-dictionary resources failed")
            return null
        }
        for (target in originalTargets) {
            val dest = File(dir, target.name)
            val path = dest.toPath()
            if (Files.isSymbolicLink(path)) {
                if (!runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) return null
            } else if (dest.isDirectory) {
                if (!dest.deleteRecursively()) return null
            }
        }
        dir
    }

    /**
     * One-time migration for devices upgraded from the legacy in-place build: restore
     * files/resources/wb*.bin from the OEM asset shipped in the host APK ONLY when they
     * differ from OEM. On a clean device this never writes into files/resources.
     */
    private fun restoreOemBaseline(targets: List<File>): Boolean {
        val tmp = File(profile.genericimeDir, "oem_baseline.tmp")
        return try {
            val sha = SchemaImportCoordinator.extractOemAssetTo(tmp)
            val dirty = targets.filter { target ->
                !target.isFile || !DigestUtil.sha256Hex(target).equals(sha, ignoreCase = true)
            }
            if (dirty.isEmpty()) {
                Log.i(TAG, "$FIELD: OEM baseline already clean sha256=$sha")
                return true
            }
            if (dirty.size != targets.size) {
                Log.w(TAG, "$FIELD: OEM baseline partially dirty targets=${dirty.joinToString { it.name }}")
            }
            for (target in dirty) {
                DigestUtil.copyAtomic(tmp, target, backup = false)
            }
            Log.i(
                TAG,
                "$FIELD: OEM baseline restored size=${tmp.length()} sha256=$sha " +
                    "targets=${dirty.joinToString { it.name }}",
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "$FIELD: OEM baseline restore failed", t)
            false
        } finally {
            runCatching { tmp.delete() }.let { }
        }
    }

    /**
     * Mirror every non-dictionary entry from files/resources into the shadow via
     * absolute symlink, so user data such as ud.bin/ma.bin stays shared with the host.
     * Symlink creation is mandatory: a static copy would silently diverge from the host.
     */
    private fun syncLinks(dir: File): Boolean {
        val seen = HashSet<String>()
        val children = sourceDir.listFiles() ?: run {
            Log.e(TAG, "$FIELD: cannot list ${sourceDir.absolutePath}")
            return false
        }
        for (child in children) {
            val name = child.name
            if (name in dictNames || name == profile.stagingName ||
                name.endsWith(".bak") || name.endsWith(".tmp") || name.endsWith(".rollback")
            ) continue
            seen.add(name)
            val dest = File(dir, name)
            if (sameLink(dest, child)) continue
            if (!removeEntry(dest)) return false
            try {
                Os.symlink(child.absolutePath, dest.absolutePath)
            } catch (t: Throwable) {
                Log.e(TAG, "$FIELD: symlink failed name=$name error=${t.message}; refusing copy fallback")
                return false
            }
        }
        for (entry in dir.listFiles().orEmpty()) {
            val name = entry.name
            if (name == MARKER || name in dictNames ||
                dictNames.any { name == "$it.bak" } || name.endsWith(".tmp")
            ) continue
            if (name !in seen && !removeEntry(entry)) return false
        }
        return true
    }

    private fun sameLink(dest: File, target: File): Boolean = runCatching {
        Files.isSymbolicLink(dest.toPath()) && Os.readlink(dest.absolutePath) == target.absolutePath
    }.getOrDefault(false)

    private fun removeEntry(file: File): Boolean {
        val path = file.toPath()
        return runCatching {
            if (Files.isSymbolicLink(path)) Files.deleteIfExists(path)
            else if (file.isDirectory) file.deleteRecursively()
            else file.exists() && file.delete()
        }.onFailure { Log.e(TAG, "$FIELD: remove shadow entry failed ${file.absolutePath}", it) }
            .getOrDefault(false)
    }
}
