package com.lookie.genericime.schema

import java.util.zip.CRC32

/**
 * OWBD (OPlus Wubi Dictionary) 二进制格式校验。
 *
 * 参考：
 * - .temp/agents/load-chain/OPlus-Wubi-load-chain-conclusion.md §2/§6：
 *   ResWubi::open 要求 size >= 0x108、4 字节对齐、头 `OWBD`、尾 magic u32 `0x4e4c544f`，
 *   且在 flag 为真时满足 `crc32(data[0:len-8]) ^ stored == -1`。
 * - .temp/agents/builder-format/REPORT.md §5：header 256 字节，尾部 8 字节 magic + CRC32。
 * - .temp/wb_custom.bin 实测：size=9704068，尾部 8 字节 `4f 54 4c 4e dd ea a2 2a`，
 *   即字节序列 `OTLN`（u32 0x4e4c544f 小端；文档字面写 `OTNL` 是未按小端还原的记法），
 *   stored=0x2aa2eadd 与 plain CRC32(0x2aa2eadd) 相同，与按位反码(0xd55d1522) 不同。
 *
 * 因此设备侧约定为反码 CRC（stored == ~crc32），而本工程 ResWubiBuilder::build
 * 当前产物写入 plain CRC32。isValidOwbd 同时兼容两种约定，既不让设备验收失败，
 * 也不把 builder 产物误判为损坏。
 */
object OwbdValidator {
    private const val MIN_SIZE = 0x108
    private const val TRAILER_SIZE = 8
    private const val HEADER_MAGIC = "OWBD"
    private const val TRAILER_MAGIC = "OTLN"
    private const val TRAILER_MAGIC_DOC = "OTNL"
    private const val CRC_MASK = 0xFFFFFFFFL

    /** CRC32 覆盖尾部 8 字节之前的所有字节，返回无符号 32 位 Long。 */
    fun crc32(bytes: ByteArray): Long {
        val crc = CRC32()
        val end = (bytes.size - TRAILER_SIZE).coerceAtLeast(0)
        crc.update(bytes, 0, end)
        return crc.value and CRC_MASK
    }

    /** 读取尾部 4 字节 little-endian 无符号 CRC；不足 8 字节返回 null。 */
    fun readStoredCrc(bytes: ByteArray): Long? {
        if (bytes.size < TRAILER_SIZE) return null
        val off = bytes.size - 4
        return ((bytes[off].toLong() and 0xFFL) or
            ((bytes[off + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[off + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[off + 3].toLong() and 0xFFL) shl 24)) and CRC_MASK
    }

    fun isValidOwbd(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_SIZE || (bytes.size and 3) != 0) return false
        if (asciiAt(bytes, 0) != HEADER_MAGIC) return false
        val tailMagic = asciiAt(bytes, bytes.size - TRAILER_SIZE)
        if (tailMagic != TRAILER_MAGIC && tailMagic != TRAILER_MAGIC_DOC) return false
        val stored = readStoredCrc(bytes) ?: return false
        val computed = crc32(bytes)
        // 设备 ResWubi::open: crc32 ^ stored == -1  =>  stored == ~computed。
        // 本工程 builder 产物: stored == computed。
        return stored == computed || stored == computed.xor(CRC_MASK)
    }

    private fun asciiAt(bytes: ByteArray, offset: Int): String =
        String(bytes, offset, 4, Charsets.US_ASCII)
}
