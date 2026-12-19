package me.rerere.rikkihub.data.cli

import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import okio.ByteString.Companion.toByteString
import java.io.File
import java.security.MessageDigest

/** A closed full history stays outside the guest. Only its selected suffix receives new turns. */
internal class AgyWindow private constructor(
    val count: Int,
    val start: Int,
    val fullHash: String,
    private val prefixHash: String,
    private val physical: Int? = null,
) {
    val legacy get() = physical == null
    val sealedSteps get() = physical ?: (count - start).coerceAtLeast(1)

    fun encode(): String = "$count $start $fullHash $prefixHash" + (physical?.let { " $it" } ?: "")

    fun merge(full: File, active: File, sessionId: String, history: List<Entry>) {
        require(history.size >= count && history.size % 2 == 0)
        AgyMixedHistory.merge(full, active, sessionId, history.drop(count), sealedSteps) { steps ->
            require(hash(steps, legacy = physical == null) == prefixHash)
        }
    }

    companion object {
        private val hashPattern = Regex("[a-f0-9]{64}")

        fun decode(value: String): AgyWindow {
            val parts = value.split(' ')
            require(parts.size in 4..5)
            val count = parts[0].toInt()
            val start = parts[1].toInt()
            require(count in 2..Int.MAX_VALUE - 2 && count % 2 == 0 && start in 0..count)
            require(hashPattern.matches(parts[2]) && hashPattern.matches(parts[3]))
            val physical = parts.getOrNull(4)?.toInt()?.also { require(it > 0) }
            require(start > 0 || physical != null)
            return AgyWindow(count, start, parts[2], parts[3], physical)
        }

        fun capture(root: File, sessionId: String, count: Int, start: Int, fullHash: String): AgyWindow {
            require(count >= 2 && count % 2 == 0 && start in 0..count)
            val steps = AgyHistoryRewriter.mixedReplay(root, sessionId)
            return AgyWindow(count, start, fullHash, hash(steps, legacy = false), steps.size)
        }

        internal fun hash(steps: List<Step>, legacy: Boolean): String {
            val hash = MessageDigest.getInstance("SHA-256")
            fun add(bytes: ByteArray) {
                hash.update(AgyProto.varint(bytes.size))
                hash.update(bytes)
            }
            for (step in steps) {
                if (legacy) {
                    add(step.payload.rewrite())
                    add(step.row.toString().encodeToByteArray())
                } else {
                    val text = when (step.kind) {
                        14 -> step.payload.message(19)?.text(2)
                        15 -> step.payload.message(20)?.text(1)
                        else -> continue
                    }
                    add(AgyProto.varint(step.kind))
                    add(text.orEmpty().encodeToByteArray())
                }
            }
            return hash.digest().toByteString().hex()
        }
    }
}
