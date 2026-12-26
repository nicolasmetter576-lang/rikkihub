package me.rerere.document.book

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

internal object TextDecoding {
    private val GB18030: Charset = Charset.forName("GB18030")
    private val BIG5: Charset = Charset.forName("Big5")
    private const val SAMPLE_BYTES = 256 * 1024
    private const val MIN_PLAUSIBLE_SHARE = 0.2

    /** The most frequent characters; wrong decodings of the same bytes hardly ever produce them. */
    private val COMMON = (
        "的一是不了在人有我他这个们中来上大为和国地到以说时要就出会可也你对生能而子那得于着下自之年过发后作里" +
            "這個們來為國說時會對於著過發後裡麼没沒道看起她都好去还還"
        ).toHashSet()

    private val DECLARED = Regex("""(?:charset|encoding)\s*=\s*["']?([A-Za-z0-9_:.\-]+)""", RegexOption.IGNORE_CASE)

    fun declared(bytes: ByteArray): Charset? {
        bom(bytes)?.let { return it }
        val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
        val name = DECLARED.find(head)?.groupValues?.get(1)?.lowercase() ?: return null
        return when {
            // GB2312 and GBK pages routinely use characters only their superset can decode.
            name == "gb2312" || name == "gbk" -> GB18030
            // The declaration itself was readable as single bytes, so it cannot be UTF-16.
            name.startsWith("utf-16") -> null
            else -> runCatching { Charset.forName(name) }.getOrNull()
        }
    }

    fun detect(bytes: ByteArray): Charset {
        bom(bytes)?.let { return it }
        unmarkedUtf16(bytes)?.let { return it }
        if (isStrictUtf8(bytes) || isMostlyUtf8(bytes)) return Charsets.UTF_8
        val sample = bytes.copyOf(minOf(bytes.size, SAMPLE_BYTES))
        return listOf(GB18030, BIG5, Charsets.UTF_16LE, Charsets.UTF_16BE).maxBy { score(sample, it) }
    }

    /** Decodes without failing, normalizes line ends and drops characters that are never novel text. */
    fun decode(bytes: ByteArray, charset: Charset): String {
        val decoded = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes))
        val out = StringBuilder(decoded.length)
        for (index in decoded.indices) {
            when (val char = decoded[index]) {
                '\r' -> if (index + 1 >= decoded.length || decoded[index + 1] != '\n') out.append('\n')
                '\uFEFF', '\u0000' -> Unit
                else -> out.append(char)
            }
        }
        return out.toString()
    }

    fun looksBinary(head: ByteArray): Boolean {
        if (bom(head) != null || unmarkedUtf16(head) != null) return false
        return head.count { it.toInt() == 0 } > head.size / 50
    }

    private fun bom(bytes: ByteArray): Charset? {
        fun at(index: Int) = bytes.getOrElse(index) { 0 }.toInt() and 0xFF
        return when {
            at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> Charsets.UTF_8
            at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16LE
            at(0) == 0xFE && at(1) == 0xFF -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** Zero bytes never occur in the other encodings, and read the wrong way round the text turns into rare characters. */
    private fun unmarkedUtf16(bytes: ByteArray): Charset? {
        val sample = bytes.copyOf(minOf(bytes.size, SAMPLE_BYTES) and 1.inv())
        if (sample.none { it.toInt() == 0 }) return null
        val (charset, share) = listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)
            .map { charset ->
                val text = String(sample, charset)
                charset to text.count { it in ' '..'~' || it == '\n' || it in COMMON || it in "，。、“”！？：" }.toDouble() / text.length
            }
            .maxBy { it.second }
        return charset.takeIf { share >= MIN_PLAUSIBLE_SHARE }
    }

    private fun isStrictUtf8(bytes: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
        true
    } catch (_: CharacterCodingException) {
        false
    }

    /** A UTF-8 file with a few broken bytes is still UTF-8, not a legacy encoding. */
    private fun isMostlyUtf8(bytes: ByteArray): Boolean {
        var valid = 0
        var broken = 0
        var index = 0
        while (index < bytes.size) {
            val lead = bytes[index].toInt() and 0xFF
            val trail = when (lead) {
                in 0xC2..0xDF -> 1
                in 0xE0..0xEF -> 2
                in 0xF0..0xF4 -> 3
                else -> 0
            }
            if (lead < 0x80) {
                index++
            } else if (trail > 0 && index + trail < bytes.size &&
                (1..trail).all { bytes[index + it].toInt() and 0xC0 == 0x80 }
            ) {
                valid++
                index += trail + 1
            } else {
                broken++
                index++
            }
        }
        return valid > 0 && broken * 20 <= valid
    }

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
}
