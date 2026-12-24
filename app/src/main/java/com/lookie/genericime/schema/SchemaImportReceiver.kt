package com.lookie.genericime.schema

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale

class SchemaImportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_LIST_RESULT -> {
                val list = intent.getStringExtra(EXTRA_LIST)
                if (list.isNullOrBlank()) return
                runCatching {
                    val dir = File(MODULE_FILES_ROOT)
                    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                        throw IOException("mkdir failed: ${dir.absolutePath}")
                    }
                    writeBytesAtomic(File(dir, SCHEMES_FILE), list.toByteArray(StandardCharsets.UTF_8))
                    Log.i(TAG, "scheme list result written bytes=${list.toByteArray(StandardCharsets.UTF_8).size}")
                }.onFailure {
                    Log.e(TAG, "scheme list result write failed", it)
                }
                return
            }
            ACTION -> Unit
            else -> return
        }
        val path = intent.getStringExtra(EXTRA_PATH)
        if (path.isNullOrBlank()) {
            Log.e(TAG, "import rejected error=missing path status=REJECTED")
            return
        }

        try {
            val source = File(path)
            if (!source.isFile) {
                Log.e(TAG, "import rejected path=$path error=not a file status=REJECTED")
                return
            }
            val extension = source.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val remoteName = when (extension) {
                "zip" -> SchemaImportCoordinator.REMOTE_PENDING_ZIP
                "txt" -> SchemaImportCoordinator.REMOTE_PENDING_TXT
                else -> {
                    Log.e(TAG, "import rejected path=$path error=unsupported extension status=REJECTED")
                    return
                }
            }

            val bytes = source.readBytes()
            val sourceSha256 = sha256Hex(bytes)
            val applied = JSONObject()
                .put("sourceSha256", sourceSha256)
                .put("status", "PENDING")
                .put("path", source.absolutePath)
                .put("time", System.currentTimeMillis())
            val appliedBytes = applied.toString().toByteArray(StandardCharsets.UTF_8)

            val directories = listOf(
                File(MODULE_FILES_ROOT),
                File(SchemaImportCoordinator.MODULE_FILES),
                File(SchemaImportCoordinator.SHARED_DIR)
            )
            for (dir in directories) {
                if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                    if (dir.absolutePath == SchemaImportCoordinator.SHARED_DIR) {
                        Log.w(TAG, "shared handoff dir unavailable: ${dir.absolutePath}")
                        continue
                    }
                throw IOException("mkdir failed: ${dir.absolutePath}")
            }
            val write = if (dir.absolutePath == SchemaImportCoordinator.SHARED_DIR) {
                ::writeTextTruncating
            } else {
                ::writeBytesAtomic
            }
                write(File(dir, remoteName), bytes)
                write(File(dir, SchemaImportCoordinator.REMOTE_APPLIED), appliedBytes)
            }

            Log.i(
                TAG,
                "import queued path=${source.absolutePath} sourceSha256=$sourceSha256 " +
                    "mode=PENDING status=PENDING"
            )
        } catch (t: Throwable) {
            val error = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            Log.e(TAG, "import failed path=$path error=$error status=REJECTED", t)
        }
    }

    companion object {
        const val ACTION = "io.github.lo0kie.genericime.IMPORT_SCHEMA"
        const val ACTION_LIST_RESULT = "io.github.lo0kie.genericime.SCHEME_LIST_RESULT"
        const val EXTRA_PATH = "path"
        const val EXTRA_LIST = "list"
        const val SCHEMES_FILE = "schemes.json"
        const val TAG = "GenericIme"
        private const val MODULE_FILES_ROOT = "/data/user/0/io.github.lo0kie.genericime/files"
    }
}
