package com.lookie.genericime.schema

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.io.FileNotFoundException

/**
 * Exposes the pending schema import from the module app's private files to the
 * hooked keyboard process through a normal Android ContentProvider. This is
 * more reliable than LSPosed remote files on this device and avoids relying on
 * world-writable /data/local/tmp handoff.
 */
class SchemaImportProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r" && mode != "r:") throw FileNotFoundException("read-only provider: $mode")
        val context = context ?: throw FileNotFoundException("no provider context")
        val callingUid = Binder.getCallingUid()
        val hostUid = runCatching {
            context.packageManager.getApplicationInfo("com.oplus.keyboard", 0).uid
        }.getOrNull()
        if (callingUid != Process.myUid() &&
            callingUid != Process.SHELL_UID &&
            callingUid != Process.ROOT_UID &&
            callingUid != hostUid
        ) {
            Log.w(TAG, "denied provider access uid=$callingUid uri=$uri")
            throw SecurityException("unauthorized provider caller uid=$callingUid")
        }
        val name = when (uri.lastPathSegment) {
            "active.zip", "zip" -> SchemaImportCoordinator.REMOTE_PENDING_ZIP
            "active.txt", "txt" -> SchemaImportCoordinator.REMOTE_PENDING_TXT
            else -> null
        }
        val roots = listOf(
            File(context.filesDir, "format_import"),
            context.filesDir
        )
        val file = roots.asSequence()
            .map { root -> if (name != null) File(root, name) else findAnyPending(root) }
            .firstOrNull { it?.isFile == true }
            ?: throw FileNotFoundException("no pending schema import: $uri")
        return runCatching { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
            .onFailure { Log.e(TAG, "openFile failed path=${file.absolutePath}", it) }
            .getOrNull() ?: throw FileNotFoundException("cannot open ${file.absolutePath}")
    }

    private fun findAnyPending(root: File): File? {
        val zip = File(root, SchemaImportCoordinator.REMOTE_PENDING_ZIP)
        if (zip.isFile) return zip
        val txt = File(root, SchemaImportCoordinator.REMOTE_PENDING_TXT)
        if (txt.isFile) return txt
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = when (uri.lastPathSegment) {
        "active.zip", "zip" -> "application/zip"
        "active.txt", "txt" -> "text/plain"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private companion object {
        const val TAG = "GenericIme"
    }
}
