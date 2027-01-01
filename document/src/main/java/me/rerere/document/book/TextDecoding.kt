package me.rerere.document.book

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal object TextDecoding {
    private val GB18030: Charset = Charset.forName("GB18030")
    private val BIG5: Charset = Charset.forName("Big5")
    private val LEGACY_CANDIDATES: List<Charset> = listOf(GB18030, BIG5, Charsets.UTF_16LE, Charsets.UTF_16BE)
    private val EMPTY_BYTES = ByteArray(0)

    private const val DECLARED_HEAD_BYTES = 2048
    private const val SAMPLE_BYTES = 256 * 1024
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val DECODE_CHAR_BUFFER_SIZE = 32 * 1024
    private const val MOSTLY_UTF8_SAMPLE_SEQUENCES = 64 * 1024
    private const val MIN_PLAUSIBLE_SHARE = 0.2

    /** The most frequent characters; wrong decodings of the same bytes hardly ever produce them. */
    private val COMMON = (
        "的一是不了在人有我他这个们中来上大为和国地到以说时要就出会可也你对生能而子那得于着下自之年过发后作里" +
            "這個們來為國說時會對於著過發後裡麼没沒道看起她都好去还還"
        ).toHashSet()

    private val DECLARED = Regex("""(?:charset|encoding)\s*=\s*["']?([A-Za-z0-9_:.\-]+)""", RegexOption.IGNORE_CASE)

    fun declared(bytes: ByteArray): Charset? {
        bom(bytes)?.let { return it }
        val head = String(bytes, 0, minOf(bytes.size, DECLARED_HEAD_BYTES), Charsets.ISO_8859_1)
        val name = DECLARED.find(head)?.groupValues?.get(1)?.lowercase() ?: return null
        return when {
            // GB2312 and GBK pages routinely use characters only their superset can decode.
            name == "gb2312" || name == "gbk" -> GB18030
            // The declaration itself was readable as single bytes, so it cannot be UTF-16.
            name.startsWith("utf-16") -> null
            else -> runCatching { Charset.forName(name) }.getOrNull()
        }
    }

    fun declared(file: File): Charset? {
        val head = file.inputStream().use { readUpTo(it, DECLARED_HEAD_BYTES, file.length()) }
        return declared(head)
    }

    fun detect(bytes: ByteArray): Charset {
        bom(bytes)?.let { return it }
        unmarkedUtf16(bytes)?.let { return it }
        if (isStrictUtf8(bytes) || isMostlyUtf8(bytes)) return Charsets.UTF_8
        return scoreLegacy(legacySample(bytes))
    }

    fun detect(file: File): Charset {
        val fileLen = file.length()
        BufferedInputStream(file.inputStream(), STREAM_BUFFER_BYTES).use { input ->
            val sample = readUpTo(input, SAMPLE_BYTES, fileLen)
            bom(sample)?.let { return it }
            unmarkedUtf16(sample)?.let { return it }

            val strict = StrictUtf8State()
            var strictOk = strict.feed(sample, sample.size)

            val mostly = MostlyUtf8State()
            mostly.feed(sample, sample.size, isFinal = false)

            if (sample.size < SAMPLE_BYTES) {
                if (strictOk && strict.finish()) return Charsets.UTF_8
                mostly.finish()
                if (mostly.isMostlyUtf8()) return Charsets.UTF_8
                return scoreLegacy(sample)
            }

            val sampleHasNonAscii = firstNonAsciiIndex(sample, sample.size) >= 0
            if (!strictOk && mostly.hasEnoughSamples() && sampleHasNonAscii) {
                if (mostly.isMostlyUtf8()) return Charsets.UTF_8
                return scoreLegacy(sample)
            }

            val buf = ByteArray(STREAM_BUFFER_BYTES)
            var lateSample: ByteArray? = null
            var lateSampleLen = 0

            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                if (strictOk) {
                    strictOk = strict.feed(buf, read)
                }
                if (!mostly.hasEnoughSamples()) {
                    mostly.feed(buf, read, isFinal = false)
                }
                if (!sampleHasNonAscii && lateSampleLen < SAMPLE_BYTES) {
                    val start = if (lateSample != null) 0 else firstNonAsciiIndex(buf, read)
                    if (start >= 0) {
                        val target = lateSample ?: ByteArray(SAMPLE_BYTES).also { lateSample = it }
                        val toCopy = minOf(read - start, SAMPLE_BYTES - lateSampleLen)
                        System.arraycopy(buf, start, target, lateSampleLen, toCopy)
                        lateSampleLen += toCopy
                    }
                }
                if (!strictOk && mostly.hasEnoughSamples() && (sampleHasNonAscii || lateSampleLen >= SAMPLE_BYTES)) {
                    break
                }
            }

            if (strictOk && strict.finish()) return Charsets.UTF_8
            mostly.finish()
            if (mostly.isMostlyUtf8()) return Charsets.UTF_8
            val capturedLateSample = lateSample
            val scoringSample = if (!sampleHasNonAscii && capturedLateSample != null && lateSampleLen > 0) {
                if (lateSampleLen == capturedLateSample.size) capturedLateSample else capturedLateSample.copyOf(lateSampleLen)
            } else {
                sample
            }
            return scoreLegacy(scoringSample)
        }
    }

    /** Decodes without failing, normalizes line ends and drops characters that are never novel text. */
    fun decode(bytes: ByteArray, charset: Charset): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(initialCharCapacity(bytes.size.toLong(), charset))
        decodeTo(ByteArrayInputStream(bytes), charset, out)
        return out.toString()
    }

    /** Streaming equivalent of [decode] for files, avoiding full-file byte and CharBuffer copies. */
    fun decode(file: File, charset: Charset): String {
        val out = StringBuilder(initialCharCapacity(file.length(), charset))
        decodeTo(file, charset, out)
        return out.toString()
    }

    /** Streams decoded, normalized text from [file] directly into [out] in fixed-size chunks. */
    fun decodeTo(file: File, charset: Charset, out: Appendable) {
        BufferedInputStream(file.inputStream(), STREAM_BUFFER_BYTES).use { stream ->
            decodeTo(stream, charset, out)
        }
    }

    fun looksBinary(head: ByteArray): Boolean {
        if (bom(head) != null || unmarkedUtf16(head) != null) return false
        return head.count { it.toInt() == 0 } > head.size / 50
    }

    internal fun isStrictUtf8(bytes: ByteArray): Boolean {
        val state = StrictUtf8State()
        return state.feed(bytes, bytes.size) && state.finish()
    }

    /** A UTF-8 file with a few broken bytes is still UTF-8, not a legacy encoding. */
    internal fun isMostlyUtf8(bytes: ByteArray): Boolean {
        val state = MostlyUtf8State()
        state.feed(bytes, bytes.size, isFinal = true)
        return state.isMostlyUtf8()
    }

    private fun decodeTo(stream: InputStream, charset: Charset, out: Appendable) {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val reader = InputStreamReader(stream, decoder)
        val buffer = CharArray(DECODE_CHAR_BUFFER_SIZE)
        var pendingCr = false
        while (true) {
            val count = reader.read(buffer, 0, buffer.size)
            if (count < 0) break
            pendingCr = normalizeAndAppend(buffer, count, pendingCr, out)
        }
        if (pendingCr) out.append('\n')
    }

    private fun normalizeAndAppend(
        chars: CharArray,
        count: Int,
        pendingCr: Boolean,
        out: Appendable,
    ): Boolean {
        var cr = pendingCr
        var runStart = 0
        var i = 0
        while (i < count) {
            val c = chars[i]
            if (cr) {
                cr = false
                if (c != '\n') out.append('\n')
            }
            when (c) {
                '\r' -> {
                    if (i > runStart) out.appendSlice(chars, runStart, i - runStart)
                    cr = true
                    runStart = i + 1
                }
                '\uFEFF', '\u0000' -> {
                    if (i > runStart) out.appendSlice(chars, runStart, i - runStart)
                    runStart = i + 1
                }
            }
            i++
        }
        if (count > runStart) {
            out.appendSlice(chars, runStart, count - runStart)
        }
        return cr
    }

    private fun Appendable.appendSlice(chars: CharArray, start: Int, len: Int) {
        if (this is StringBuilder) {
            append(chars, start, len)
        } else {
            append(CharBuffer.wrap(chars, start, len))
        }
    }

    private fun initialCharCapacity(byteLength: Long, charset: Charset): Int {
        if (byteLength <= 0L) return 0
        val divisor = when (charset) {
            Charsets.UTF_8 -> 3L
            Charsets.UTF_16LE, Charsets.UTF_16BE, GB18030, BIG5 -> 2L
            else -> 1L
        }
        val estimated = (byteLength + divisor - 1L) / divisor
        return estimated.coerceIn(64L, 32L * 1024 * 1024).toInt()
    }

    private fun bom(bytes: ByteArray): Charset? {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return Charsets.UTF_8
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
        }
        return null
    }

    /** Zero bytes never occur in the other encodings, and read the wrong way round the text turns into rare characters. */
    private fun unmarkedUtf16(bytes: ByteArray): Charset? {
        val evenLen = minOf(bytes.size, SAMPLE_BYTES) and 1.inv()
        if (evenLen == 0) return null
        var hasZero = false
        for (i in 0 until evenLen) {
            if (bytes[i].toInt() == 0) {
                hasZero = true
                break
            }
        }
        if (!hasZero) return null
        val leShare = utf16PlausibleShare(String(bytes, 0, evenLen, Charsets.UTF_16LE))
        val beShare = utf16PlausibleShare(String(bytes, 0, evenLen, Charsets.UTF_16BE))
        val bestCharset = if (beShare > leShare) Charsets.UTF_16BE else Charsets.UTF_16LE
        val bestShare = if (beShare > leShare) beShare else leShare
        return bestCharset.takeIf { bestShare >= MIN_PLAUSIBLE_SHARE }
    }

    private fun utf16PlausibleShare(text: String): Double {
        if (text.isEmpty()) return 0.0
        var plausible = 0
        for (c in text) {
            if (c in ' '..'~' || c == '\n' || c in COMMON || c in "，。、“”！？：") plausible++
        }
        return plausible.toDouble() / text.length
    }

    private fun legacySample(bytes: ByteArray): ByteArray {
        if (bytes.size <= SAMPLE_BYTES) return bytes
        if (firstNonAsciiIndex(bytes, SAMPLE_BYTES) >= 0) {
            return bytes.copyOf(SAMPLE_BYTES)
        }
        val firstNonAscii = firstNonAsciiIndex(bytes, bytes.size, start = SAMPLE_BYTES)
        if (firstNonAscii < 0) return bytes.copyOf(SAMPLE_BYTES)
        return bytes.copyOfRange(firstNonAscii, minOf(bytes.size, firstNonAscii + SAMPLE_BYTES))
    }

    private fun firstNonAsciiIndex(bytes: ByteArray, length: Int, start: Int = 0): Int {
        for (i in start until length) {
            if (bytes[i].toInt() < 0) return i
        }
        return -1
    }

    private fun scoreLegacy(sample: ByteArray): Charset =
        LEGACY_CANDIDATES.maxBy { score(sample, it) }

    private fun score(sample: ByteArray, charset: Charset): Double {
        val text = decode(sample, charset)
        var common = 0
        var broken = 0
        var wide = 0
        for (char in text) {
            if (char == '\uFFFD') broken++
            if (char.code >= 0x80) {
                wide++
                if (char in COMMON) common++
            }
        }
        return if (wide == 0) 0.0 else (common - broken * 2.0) / wide
    }

    private fun readUpTo(input: InputStream, limit: Int, hintSize: Long): ByteArray {
        if (limit <= 0) return EMPTY_BYTES
        if (hintSize == 0L) {
            val first = input.read()
            if (first < 0) return EMPTY_BYTES
            val out = ByteArray(minOf(limit, STREAM_BUFFER_BYTES))
            out[0] = first.toByte()
            return continueReadUpTo(input, out, 1, limit)
        }
        val initial = when {
            hintSize in 1L until limit.toLong() -> minOf(limit, hintSize.toInt() + 1)
            hintSize >= limit.toLong() -> limit
            else -> minOf(limit, STREAM_BUFFER_BYTES)
        }
        return continueReadUpTo(input, ByteArray(initial), 0, limit)
    }

    private fun continueReadUpTo(input: InputStream, initialBuf: ByteArray, startSize: Int, limit: Int): ByteArray {
        var buf = initialBuf
        var size = startSize
        while (size < limit) {
            if (size == buf.size) {
                buf = buf.copyOf(minOf(limit, buf.size * 2))
            }
            val count = input.read(buf, size, minOf(buf.size, limit) - size)
            if (count < 0) break
            size += count
        }
        return if (size == buf.size) buf else buf.copyOf(size)
    }

    /**
     * Zero-allocation streaming RFC 3629 UTF-8 validator, semantically equivalent to
     * `Charsets.UTF_8.newDecoder()` (rejects overlong forms, UTF-16 surrogates U+D800..U+DFFF,
     * code points above U+10FFFF, stray continuations, and truncated trailing sequences).
     */
    private class StrictUtf8State {
        private var remaining = 0
        private var minNext = 0x80
        private var maxNext = 0xBF

        fun feed(bytes: ByteArray, length: Int): Boolean {
            var i = 0
            while (i < length) {
                val b = bytes[i].toInt() and 0xFF
                if (remaining == 0) {
                    if (b < 0x80) {
                        i++
                        continue
                    }
                    when (b) {
                        in 0xC2..0xDF -> {
                            remaining = 1
                            minNext = 0x80
                            maxNext = 0xBF
                        }
                        0xE0 -> {
                            remaining = 2
                            minNext = 0xA0
                            maxNext = 0xBF
                        }
                        in 0xE1..0xEC, in 0xEE..0xEF -> {
                            remaining = 2
                            minNext = 0x80
                            maxNext = 0xBF
                        }
                        0xED -> {
                            remaining = 2
                            minNext = 0x80
                            maxNext = 0x9F
                        }
                        0xF0 -> {
                            remaining = 3
                            minNext = 0x90
                            maxNext = 0xBF
                        }
                        in 0xF1..0xF3 -> {
                            remaining = 3
                            minNext = 0x80
                            maxNext = 0xBF
                        }
                        0xF4 -> {
                            remaining = 3
                            minNext = 0x80
                            maxNext = 0x8F
                        }
                        else -> return false
                    }
                } else {
                    if (b < minNext || b > maxNext) return false
                    remaining--
                    minNext = 0x80
                    maxNext = 0xBF
                }
                i++
            }
            return true
        }

        fun finish(): Boolean = remaining == 0
    }

    /**
     * Streaming bounded-window counter for the "mostly UTF-8" heuristic, using a 3-byte carry
     * buffer so multibyte sequences split across chunk boundaries match full-buffer scanning.
     */
    private class MostlyUtf8State {
        private var valid = 0
        private var broken = 0
        private val carry = ByteArray(3)
        private var carryLen = 0

        fun hasEnoughSamples(): Boolean = valid + broken >= MOSTLY_UTF8_SAMPLE_SEQUENCES

        fun feed(bytes: ByteArray, length: Int, isFinal: Boolean) {
            if ((length <= 0 && !isFinal) || hasEnoughSamples()) return
            val total = carryLen + length
            val limit = if (isFinal) total else maxOf(0, total - 3)

            var index = 0
            while (index < limit && !hasEnoughSamples()) {
                val lead = (if (index < carryLen) carry[index] else bytes[index - carryLen]).toInt() and 0xFF
                if (lead < 0x80) {
                    index++
                    continue
                }
                val trail = when (lead) {
                    in 0xC2..0xDF -> 1
                    in 0xE0..0xEF -> 2
                    in 0xF0..0xF4 -> 3
                    else -> 0
                }
                if (trail > 0 && index + trail < total) {
                    var ok = true
                    var k = 1
                    while (k <= trail) {
                        val pos = index + k
                        val next = (if (pos < carryLen) carry[pos] else bytes[pos - carryLen]).toInt() and 0xFF
                        if (next and 0xC0 != 0x80) {
                            ok = false
                            break
                        }
                        k++
                    }
                    if (ok) {
                        valid++
                        index += trail + 1
                        continue
                    }
                }
                broken++
                index++
            }

            if (isFinal || hasEnoughSamples()) {
                carryLen = 0
            } else {
                val remaining = total - index
                var k = 0
                while (k < remaining) {
                    val pos = index + k
                    carry[k] = if (pos < carryLen) carry[pos] else bytes[pos - carryLen]
                    k++
                }
                carryLen = remaining
            }
        }

        fun finish() {
            if (carryLen > 0 && !hasEnoughSamples()) {
                feed(EMPTY_BYTES, 0, isFinal = true)
            }
        }

        fun isMostlyUtf8(): Boolean = valid > 0 && broken * 20 <= valid
    }
}
