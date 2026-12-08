package me.rerere.lansync

import java.security.MessageDigest

/**
 * A Syncthing device ID: the SHA-256 of the device certificate's DER bytes.
 *
 * Shown as base32 split into four 13-character groups, each followed by a check character (Syncthing's base32 Luhn
 * variant, kept as Syncthing has it), then regrouped into eight groups of seven joined by `-`.
 */
@JvmInline
value class DeviceId private constructor(private val hex: String) {
    val bytes: ByteArray get() = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** The first 64 bits, used as `modified_by` in version vectors and in conflict copy names. */
    val shortId: Long get() = bytes.take(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }

    /** The first group of [toString]: how Syncthing shows a [shortId]. */
    val shortString: String get() = base32(bytes).take(7)

    override fun toString(): String {
        val plain = base32(bytes)
        val checked = plain.chunked(13).joinToString("") { it + luhn(it) }
        return checked.chunked(7).joinToString("-")
    }

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        /** A `modified_by` value as Syncthing prints it (`ShortID.String`): empty for 0. */
        fun shortString(shortId: Long): String =
            if (shortId == 0L) "" else base32(ByteArray(8) { (shortId ushr (56 - 8 * it)).toByte() }).take(7)

        fun fromCertificate(der: ByteArray): DeviceId = fromBytes(MessageDigest.getInstance("SHA-256").digest(der))

        fun fromBytes(bytes: ByteArray): DeviceId {
            require(bytes.size == 32) { "A device ID is 32 bytes, got ${bytes.size}" }
            return DeviceId(bytes.joinToString("") { "%02x".format(it) })
        }

        /**
         * Parses what a user pastes: case and `-`/space separators are ignored, and the digits people type for
         * look-alike letters (0, 1, 8) are read as O, I, B, as Syncthing does. The 52-character form without
         * check characters is accepted too.
         */
        fun parse(text: String): DeviceId {
            val s = text.uppercase().filterNot { it == '-' || it == ' ' }
                .map { when (it) { '0' -> 'O'; '1' -> 'I'; '8' -> 'B'; else -> it } }
                .joinToString("")
            val plain = when (s.length) {
                56 -> s.chunked(14).joinToString("") { group ->
                    val data = group.dropLast(1)
                    require(luhn(data) == group.last()) { "Device ID check character mismatch" }
                    data
                }
                52 -> s
                else -> throw IllegalArgumentException("A device ID has 56 characters, got ${s.length}")
            }
            require(plain.all { it in ALPHABET }) { "Device ID contains characters outside base32" }
            return fromBytes(unbase32(plain))
        }

        private fun base32(bytes: ByteArray): String = buildString {
            var buffer = 0
            var bits = 0
            for (b in bytes) {
                buffer = (buffer shl 8) or (b.toInt() and 0xff)
                bits += 8
                while (bits >= 5) {
                    append(ALPHABET[(buffer shr (bits - 5)) and 31])
                    bits -= 5
                }
            }
            if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 31])
        }

        private fun unbase32(s: String): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            for (c in s) {
                buffer = (buffer shl 5) or ALPHABET.indexOf(c)
                bits += 5
                if (bits >= 8) {
                    out.write((buffer shr (bits - 8)) and 0xff)
                    bits -= 8
                }
            }
            return out.toByteArray()
        }

        private fun luhn(s: String): Char {
            var factor = 1
            var sum = 0
            for (c in s) {
                val addend = factor * ALPHABET.indexOf(c)
                factor = if (factor == 2) 1 else 2
                sum += addend / 32 + addend % 32
            }
            return ALPHABET[(32 - sum % 32) % 32]
        }
    }
}
