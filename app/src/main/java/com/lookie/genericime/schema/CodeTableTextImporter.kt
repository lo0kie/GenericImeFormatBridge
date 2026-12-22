package com.lookie.genericime.schema

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Generic baidu-txt input format adapter.
 *
 * Accepts either `code word...` or `word... code` lines and expands them into
 * canonical-tsv (`word<TAB>code`) lines. This is an input format adapter only;
 * downstream table layout and activation semantics live in the profile and
 * format registry.
 */
object CodeTableTextImporter {
    data class TxtParseResult(val lines: List<String>, val skipped: Int, val groups: Int)

    private const val MAX_GROUPS = 200_000
    private const val MAX_CANDIDATES = 9
    private const val MAX_WORD_LENGTH = 63
    private const val MAX_TOKENS = 1 + MAX_CANDIDATES
    private val CODE_REGEX = Regex("^[A-Za-z]{1,4}$")
    private val GBK: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    fun parse(text: String): TxtParseResult {
        val source = if (text.startsWith("\uFEFF")) text.substring(1) else text
        val lines = ArrayList<String>(MAX_GROUPS)
        val seen = HashSet<String>(MAX_GROUPS)
        var skipped = 0
        var groups = 0

        source.lineSequence().forEach { rawLine ->
            if (groups >= MAX_GROUPS) {
                skipped++
                return@forEach
            }

            val tokens = splitTokens(rawLine)
            if (tokens.size < 2 || tokens.size > MAX_TOKENS) {
                skipped++
                return@forEach
            }

            val first = tokens[0]
            val last = tokens[tokens.size - 1]
            val code: String
            val candidates: List<String>
            when {
                CODE_REGEX.matches(first) -> {
                    code = first.lowercase(Locale.ROOT)
                    candidates = tokens.subList(1, tokens.size)
                }
                CODE_REGEX.matches(last) -> {
                    code = last.lowercase(Locale.ROOT)
                    candidates = tokens.subList(0, tokens.size - 1)
                }
                else -> {
                    skipped++
                    return@forEach
                }
            }

            if (candidates.isEmpty() || candidates.size > MAX_CANDIDATES ||
                candidates.any { !isValidCandidate(it) }
            ) {
                skipped++
                return@forEach
            }

            groups++
            for (word in candidates) {
                if (seen.add(dedupKey(code, word))) {
                    lines.add("$word\t$code")
                }
            }
        }

        return TxtParseResult(lines = lines, skipped = skipped, groups = groups)
    }

    /** Canonical-tsv (`word<TAB>code`) output of the baidu-txt input adapter. */
    fun convertToCanonicalTable(text: String): String =
        parse(text).lines.joinToString("\n", postfix = "\n")

    /** Legacy method alias for [convertToCanonicalTable]. */
    fun convertToGenericTable(text: String): String = convertToCanonicalTable(text)

    /** Detects BOM first, then strict UTF-8, UTF-16 heuristics, GBK, and UTF-8 fallback. */
    fun decode(bytes: ByteArray): String {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return decodeOrFallback(bytes, Charsets.UTF_8, 3)
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return decodeOrFallback(bytes, Charsets.UTF_16LE, 2)
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return decodeOrFallback(bytes, Charsets.UTF_16BE, 2)
        }

        decodeStrict(bytes, Charsets.UTF_8)?.let { return it }
        detectUtf16WithoutBom(bytes)?.let { charset ->
            decodeStrict(bytes, charset)?.let { return it }
        }
        GBK?.let { charset ->
            decodeStrict(bytes, charset)?.let { return it }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun splitTokens(line: String): List<String> {
        if (line.isEmpty()) return emptyList()
        val tokens = ArrayList<String>(MAX_TOKENS)
        var start = 0
        for (i in line.indices) {
            val c = line[i]
            if (c == ' ' || c == '\t') {
                if (i > start) {
                    tokens.add(line.substring(start, i))
                    if (tokens.size > MAX_TOKENS) return tokens
                }
                start = i + 1
            }
        }
        if (start < line.length) {
            tokens.add(line.substring(start))
        }
        return tokens
    }

    private fun isValidCandidate(token: String): Boolean {
        if (token.isEmpty()) return false
        if (token.indexOf('\t') >= 0 || token.indexOf('\n') >= 0 || token.indexOf('\r') >= 0) {
            return false
        }
        return token.codePointCount(0, token.length) <= MAX_WORD_LENGTH
    }

    private fun dedupKey(code: String, word: String): String =
        code.length.toString() + ':' + code + word.length.toString() + ':' + word

    private fun startsWith(bytes: ByteArray, vararg prefix: Int): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i].toByte()) return false
        }
        return true
    }

    private fun decodeOrFallback(bytes: ByteArray, charset: Charset, offset: Int): String {
        val length = bytes.size - offset
        return decodeStrict(bytes, charset, offset, length)
            ?: String(bytes, offset, length, charset)
    }

    private fun decodeStrict(
        bytes: ByteArray,
        charset: Charset,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): String? = runCatching {
        charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, length))
            .toString()
    }.getOrNull()

    private fun detectUtf16WithoutBom(bytes: ByteArray): Charset? {
        if (bytes.size < 2 || bytes.size % 2 != 0) return null
        var evenZero = 0
        var oddZero = 0
        for (i in bytes.indices) {
            if (bytes[i] == 0.toByte()) {
                if (i % 2 == 0) evenZero++ else oddZero++
            }
        }
        val half = bytes.size / 2
        val evenRatio = evenZero.toDouble() / half
        val oddRatio = oddZero.toDouble() / half
        return when {
            oddRatio > 0.30 && evenRatio < 0.10 -> Charsets.UTF_16LE
            evenRatio > 0.30 && oddRatio < 0.10 -> Charsets.UTF_16BE
            else -> null
        }
    }
}
