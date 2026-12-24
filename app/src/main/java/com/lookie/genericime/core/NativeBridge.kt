package com.lookie.genericime.core

import com.lookie.genericime.compat.NativeAbiProfile
import com.lookie.genericime.format.FormatIds
import java.util.concurrent.atomic.AtomicBoolean

object NativeBridge {
    private const val LIB = "genericime_native"
    private val loaded = AtomicBoolean(false)
    private val abiLock = Any()
    private var pendingAbi: NativeAbiProfile? = null
    @Volatile private var abiApplied = false

    // abiInts() allocates a fresh IntArray (and the log builds a fresh String) on
    // every call. Cache both per profile instance so repeated ensureLoaded/configure
    // with the same profile never re-allocate them. All access is under abiLock.
    private var cachedAbiProfile: NativeAbiProfile? = null
    private var cachedAbiInts: IntArray? = null
    private var cachedOffsetsLabel: String? = null

    private fun abiIntsFor(profile: NativeAbiProfile): IntArray {
        if (cachedAbiProfile === profile) cachedAbiInts?.let { return it }
        return profile.abiInts().also {
            cachedAbiProfile = profile
            cachedAbiInts = it
            cachedOffsetsLabel = null
        }
    }

    private fun offsetsLabelFor(profile: NativeAbiProfile): String {
        if (cachedAbiProfile !== profile) abiIntsFor(profile)
        return cachedOffsetsLabel ?: cachedAbiInts!!.joinToString().also { cachedOffsetsLabel = it }
    }

    fun ensureLoaded(libraryPath: String? = null) {
        if (!loaded.get()) {
            synchronized(abiLock) {
                if (!loaded.get()) {
                    try {
                        if (libraryPath != null) System.load(libraryPath) else System.loadLibrary(LIB)
                        loaded.set(true)
                        GenericLog.nativeI("loaded $LIB from ${libraryPath ?: "classloader"}")
                    } catch (t: Throwable) {
                        GenericLog.nativeE("load $LIB failed", t)
                        throw t
                    }
                }
            }
        }
        applyPendingAbi()
    }

    internal fun configure(profile: NativeAbiProfile) {
        synchronized(abiLock) {
            pendingAbi = profile
            abiApplied = false
        }
        if (loaded.get()) applyPendingAbi()
    }

    private fun applyPendingAbi() {
        if (abiApplied) return
        val profile = synchronized(abiLock) { pendingAbi } ?: return
        synchronized(abiLock) {
            if (abiApplied) return
            val offsets = abiIntsFor(profile)
            val ok = runCatching {
                configureAbi(
                    offsets,
                    profile.fstScanIds,
                    profile.zWildcardOffsets,
                    profile.zWildcardEnabledBytes,
                    profile.zWildcardDisabledBytes,
                    profile.engineLibrary,
                    profile.okimLibrary,
                )
            }.onFailure { GenericLog.nativeE("configure native ABI failed", it) }.getOrDefault(false)
            if (!ok) return
            abiApplied = true
            GenericLog.nativeI("native ABI configured profileOffsets=${offsetsLabelFor(profile)}")
        }
    }

    external fun configureAbi(
        offsets: IntArray,
        fstIds: IntArray,
        zOffsets: IntArray,
        zEnabled: ByteArray,
        zDisabled: ByteArray,
        engineLibrary: String,
        okimLibrary: String,
    ): Boolean

    /**
     * Generic native entry point. The native side validates the adapter id and
     * the shape of [inputs]/[resources] before touching the OKIM builder.
     */
    external fun buildTables(
        inputs: Array<String>,
        output: String,
        adapter: String,
        resources: IntArray,
    ): Int

    /** Legacy compatibility wrapper; keeps the old JNI-facing Kotlin API stable. */
    fun build(
        input86: String,
        input98: String,
        inputNew: String,
        output: String,
        fst1: Int,
        fst2: Int,
    ): Int = buildTables(
        arrayOf(input86, input98, inputNew),
        output,
        FormatIds.BUILDER_OKIM_3,
        intArrayOf(fst1, fst2),
    )

    external fun setZWildcardEnabled(enabled: Boolean): Boolean

    /** Read-only ABI byte-pattern check; returns 0=unconfigured, 1=deferred, 2=ok, 3=mismatch. */
    external fun verifyAbi(): Int

    fun verifyConfiguredAbi() {
        ensureLoaded()
        applyPendingAbi()
        when (verifyAbi()) {
            0 -> GenericLog.e("ABI verify failed: native ABI not configured")
            1 -> GenericLog.i("ABI verify deferred: okim library not mapped yet")
            2 -> GenericLog.i("ABI verify ok")
            else -> GenericLog.e("ABI verify FAILED: Z wildcard bytes mismatch, update NativeAbiProfile")
        }
    }
}
