package com.lookie.genericime.core

import com.lookie.genericime.compat.TargetRuntime
import java.io.File

internal object ZWildcardController {
    private val stateFile: File get() = File(TargetRuntime.current.zWildcardStateFile)
    private val lock = Any()

    fun isEnabled(): Boolean = runCatching {
        val path = stateFile.absolutePath
        val exists = stateFile.exists()
        val enabled = if (!exists) true else stateFile.readText().trim() == "1"
        GenericLog.d("Z wildcard read state path=$path exists=$exists enabled=$enabled")
        enabled
    }.onFailure {
        GenericLog.e("Z wildcard read state failed path=${stateFile.absolutePath}", it)
    }.getOrDefault(true)

    fun setEnabled(enabled: Boolean): Boolean = synchronized(lock) {
        val previous = isEnabled()
        runCatching {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(if (enabled) "1\n" else "0\n")
        }.onFailure {
            GenericLog.e("Z wildcard write state failed path=${stateFile.absolutePath}", it)
            return@synchronized false
        }
        if (!applyNative(enabled)) {
            runCatching { stateFile.writeText(if (previous) "1\n" else "0\n") }.let { }
            GenericLog.e("Z wildcard apply failed, rolled back state from=$previous to=$enabled")
            return@synchronized false
        }
        GenericLog.i("Z wildcard state changed from=$previous to=$enabled path=${stateFile.absolutePath}")
        true
    }

    fun applyStored(): Boolean = synchronized(lock) {
        val enabled = isEnabled()
        val ok = applyNative(enabled)
        GenericLog.i("Z wildcard restored enabled=$enabled ok=$ok path=${stateFile.absolutePath}")
        ok
    }

    private fun applyNative(enabled: Boolean): Boolean = runCatching {
        if (!GenericImeRuntime.ensureNativeLoaded()) {
            GenericLog.e("Z wildcard native library unavailable")
            false
        } else {
            NativeBridge.setZWildcardEnabled(enabled)
        }
    }.onFailure {
        GenericLog.e("Z wildcard native patch failed enabled=$enabled", it)
    }.getOrDefault(false)
}
