package com.lookie.genericime.util

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32

internal object DigestUtil {
    private const val BUFFER_SIZE = 64 * 1024

    fun sha256Hex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    fun sha256Hex(file: File): String {
        if (!file.isFile) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    fun crc32(file: File): Long {
        if (!file.isFile) return 0L
        val crc = CRC32()
        val buffer = ByteArray(BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
            }
        }
        return crc.value and 0xFFFFFFFFL
    }

    fun sha256AndCrc32(file: File): Pair<String, Long> {
        if (!file.isFile) return "" to 0L
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        val buffer = ByteArray(BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                crc.update(buffer, 0, read)
            }
        }
        return hex(digest.digest()) to (crc.value and 0xFFFFFFFFL)
    }

    fun copyAtomic(source: File, target: File, backup: Boolean = true) {
        require(source.isFile) { "source missing: ${source.absolutePath}" }
        val parent = target.parentFile ?: throw IllegalArgumentException("target has no parent: ${target.absolutePath}")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("mkdir failed: ${parent.absolutePath}")
        val tmp = File(parent, "${target.name}.tmp")
        source.inputStream().use { input ->
            FileOutputStream(tmp, false).use { output ->
                input.copyTo(output, BUFFER_SIZE)
                output.flush()
                output.fd.sync()
            }
        }
        if (backup && target.isFile) {
            val bak = File(parent, "${target.name}.bak")
            if (bak.exists() && !bak.delete()) throw IllegalStateException("delete backup failed: ${bak.absolutePath}")
            if (!target.renameTo(bak)) throw IllegalStateException("backup failed: ${target.absolutePath}")
        }
        if (!tmp.renameTo(target)) throw IllegalStateException("rename failed: ${tmp.absolutePath} -> ${target.absolutePath}")
        target.setReadable(true, false)
    }

    fun writeBytesAtomic(target: File, bytes: ByteArray, backup: Boolean = true) {
        val parent = target.parentFile ?: throw IllegalArgumentException("target has no parent: ${target.absolutePath}")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("mkdir failed: ${parent.absolutePath}")
        val tmp = File(parent, "${target.name}.tmp")
        FileOutputStream(tmp, false).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        if (backup && target.isFile) {
            val bak = File(parent, "${target.name}.bak")
            if (bak.exists() && !bak.delete()) throw IllegalStateException("delete backup failed: ${bak.absolutePath}")
            if (!target.renameTo(bak)) throw IllegalStateException("backup failed: ${target.absolutePath}")
        }
        if (!tmp.renameTo(target)) throw IllegalStateException("rename failed: ${tmp.absolutePath} -> ${target.absolutePath}")
        target.setReadable(true, false)
    }

    private fun hex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            out.append(chars[value ushr 4]).append(chars[value and 0x0f])
        }
        return out.toString()
    }
}
